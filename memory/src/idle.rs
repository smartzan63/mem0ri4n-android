//! Stable loopback endpoint for both the MCP server and the folder indexer.
use super::{Worker, address, launch};
use axum::{
    Router,
    body::Bytes,
    extract::State,
    http::{HeaderMap, StatusCode},
    routing::post,
};
use std::{
    io,
    net::TcpListener,
    path::{Path, PathBuf},
    sync::{
        Arc,
        atomic::{AtomicU32, Ordering},
        mpsc,
    },
    thread,
    time::{Duration, Instant},
};
use tokio::sync::{Mutex, oneshot};

const IDLE: Duration = Duration::from_secs(30);

struct Model {
    running: Option<(Worker, u16)>,
    last_used: Instant,
    npu: bool,
    bin: PathBuf,
    files: PathBuf,
    stop: mpsc::Receiver<()>,
}
impl Model {
    // The gateway and database outlive a trimmed embedding worker.
    // Reap the old PID before connecting to its former loopback port.
    fn release_exited(&mut self, pid: &AtomicU32) -> io::Result<()> {
        if let Some((worker, _)) = &mut self.running {
            if let Some(status) = worker.child.try_wait()? {
                let old = pid.swap(0, Ordering::Relaxed);
                drop(self.running.take());
                let backend = if self.npu { "Hexagon" } else { "CPU" };
                println!("Ready on {backend} · Nomic PID {old} exited ({status}), reload on demand");
            }
        }
        Ok(())
    }
}

struct Shared {
    model: Mutex<Model>,
    token: String,
    client: reqwest::Client,
    pid: Arc<AtomicU32>,
    stats: Arc<std::sync::Mutex<Stats>>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub struct Stats {
    pub npu: bool,
    pub requests: u64,
    pub elapsed_us: u128,
}

pub struct Gateway {
    pub port: u16,
    pub pid: Arc<AtomicU32>,
    pub stats: Arc<std::sync::Mutex<Stats>>,
    shared: Arc<Shared>,
    cancel: mpsc::Sender<()>,
    shutdown: Option<oneshot::Sender<()>>,
    server: Option<thread::JoinHandle<io::Result<()>>>,
}

impl Gateway {
    pub fn start(
        bin: &Path,
        files: &Path,
        token: String,
        npu: bool,
        initial: (Worker, u16),
    ) -> io::Result<Self> {
        let socket = TcpListener::bind(address(0))?;
        socket.set_nonblocking(true)?;
        let port = socket.local_addr()?.port();
        let pid = Arc::new(AtomicU32::new(initial.0.child.id()));
        let (cancel, stop) = mpsc::channel();
        let (shutdown, done) = oneshot::channel();
        let stats = Arc::new(std::sync::Mutex::new(Stats { npu, requests: 0, elapsed_us: 0 }));
        let shared = Arc::new(Shared {
            stats: stats.clone(),
            model: Mutex::new(Model {
                running: Some(initial),
                last_used: Instant::now(),
                npu,
                bin: bin.into(),
                files: files.into(),
                stop,
            }),
            token,
            pid: pid.clone(),
            client: reqwest::Client::builder()
                .no_proxy()
                .redirect(reqwest::redirect::Policy::none())
                .timeout(Duration::from_secs(60))
                .build()
                .map_err(io::Error::other)?,
        });
        let app = Router::new()
            .route("/v1/embeddings", post(embed))
            .with_state(shared.clone());
        // Keep the thread that spawns a worker alive until shutdown (PDEATHSIG).
        let server = thread::Builder::new()
            .name("embeddings".into())
            .spawn(move || {
                tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()?
                    .block_on(async move {
                        let listener = tokio::net::TcpListener::from_std(socket)?;
                        tokio::select! {
                            result = axum::serve(listener,app).into_future() => result,
                            _ = done => Ok(()),
                        }
                    })
            })?;
        Ok(Self {
            port,
            pid,
            stats,
            shared,
            cancel,
            shutdown: Some(shutdown),
            server: Some(server),
        })
    }

    pub fn maintain(&self) -> io::Result<()> {
        if self.server.as_ref().is_some_and(|s| s.is_finished()) {
            return Err(io::Error::other("Embedding listener exited"));
        }
        // Never unload during startup, inference or response transfer.
        if let Ok(mut model) = self.shared.model.try_lock() {
            if model.last_used.elapsed() >= IDLE && model.running.is_some() {
                self.pid.store(0, Ordering::Relaxed);
                drop(model.running.take());
            } else {
                model.release_exited(&self.pid)?;
            }
        }
        Ok(())
    }
}
impl Drop for Gateway {
    fn drop(&mut self) {
        let _ = self.cancel.send(());
        drop(self.shutdown.take());
        if let Some(server) = self.server.take() {
            let _ = server.join();
        }
    }
}

async fn embed(
    State(state): State<Arc<Shared>>,
    headers: HeaderMap,
    body: Bytes,
) -> Result<(StatusCode, Bytes), StatusCode> {
    use StatusCode as Code;
    if headers
        .get("authorization")
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.strip_prefix("Bearer "))
        != Some(&state.token)
    {
        return Err(Code::UNAUTHORIZED);
    }
    let started = Instant::now();
    let mut model = state.model.lock().await;
    model.release_exited(&state.pid).map_err(|_| Code::SERVICE_UNAVAILABLE)?;
    if model.running.is_none() {
        let start = |npu| launch(&model.bin, &model.files, &state.token, npu, &model.stop);
        let (running, fallback) = match start(model.npu) {
            Err(e) if model.npu => (start(false), Some(e)),
            other => (other, None),
        };
        let running = running
            .map_err(|_| Code::SERVICE_UNAVAILABLE)?
            .ok_or(Code::SERVICE_UNAVAILABLE)?;
        if let Some(reason) = fallback {
            model.npu = false;
            state.stats.lock().unwrap().npu = false;
            println!("Ready on CPU fallback ({reason})");
        }
        state.pid.store(running.0.child.id(), Ordering::Relaxed);
        model.running = Some(running);
    }
    let port = model.running.as_ref().unwrap().1;
    let result = async {
        let response = state
            .client
            .post(format!("http://127.0.0.1:{port}/v1/embeddings"))
            .bearer_auth(&state.token)
            .header("content-type", "application/json")
            .body(body)
            .send()
            .await?;
        Ok::<_, reqwest::Error>((response.status(), response.bytes().await?))
    }
    .await;
    model.last_used = Instant::now();
    if matches!(&result, Ok((code, _)) if code.is_success()) {
        let mut stats = state.stats.lock().unwrap();
        stats.requests += 1;
        stats.elapsed_us += started.elapsed().as_micros();
    }
    result.map_err(|_| Code::BAD_GATEWAY)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::process::{Command, Stdio};

    #[test]
    fn exited_model_leaves_gateway_alive_and_cold() {
        let mut child = Command::new(std::env::current_exe().unwrap())
            .arg("--list")
            .stdout(Stdio::null())
            .spawn()
            .unwrap();
        assert!(child.wait().unwrap().success());
        let worker = Worker { name: "test", child };
        let gateway = Gateway::start(
            Path::new("."), Path::new("."), "test".into(), false, (worker, 0)
        ).unwrap();
        assert_ne!(gateway.pid.load(Ordering::Relaxed), 0);
        gateway.maintain().unwrap();
        assert_eq!(gateway.pid.load(Ordering::Relaxed), 0);
        assert!(gateway.shared.model.try_lock().unwrap().running.is_none());
        assert!(std::net::TcpStream::connect(address(gateway.port)).is_ok());
        gateway.maintain().unwrap();
    }
}
