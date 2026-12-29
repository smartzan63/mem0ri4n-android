//! One authenticated route for both the MCP process and the folder indexer.
//! A stalled request can wake Samsung's frozen service without resubmitting text.
use super::address;
use axum::{
    Router,
    body::Bytes,
    http::{HeaderMap, StatusCode},
    routing::post,
};
use std::{io, net::TcpListener, thread, time::Duration};
use tokio::sync::oneshot;

pub struct Relay {
    pub port: u16,
    stop: Option<oneshot::Sender<()>>,
    task: Option<thread::JoinHandle<io::Result<()>>>,
}

async fn forward(
    client: reqwest::Client,
    port: u16,
    key: String,
    body: Bytes,
) -> Result<(StatusCode, Bytes), StatusCode> {
    let request = async {
        let response = client
            .post(format!("http://127.0.0.1:{port}/v1/embeddings"))
            .bearer_auth(key)
            .header("content-type", "application/json")
            .body(body)
            .send()
            .await?;
        Ok::<_, reqwest::Error>((response.status(), response.bytes().await?))
    };
    tokio::pin!(request);
    let mut delay = Duration::from_millis(650);
    loop {
        tokio::select! {
            biased;
            result = &mut request => return result.map_err(|_|StatusCode::BAD_GATEWAY),
            _ = tokio::time::sleep(delay) => {
                // Engine consumes this control line on the existing private pipe.
                println!("NOMIC_WAKE");
                delay = Duration::from_millis(950);
            }
        }
    }
}

impl Relay {
    pub fn start(upstream: u16, key: String, local: String) -> io::Result<Self> {
        let socket = TcpListener::bind(address(0))?;
        let port = socket.local_addr()?.port();
        socket.set_nonblocking(true)?;
        let client = reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .retry(reqwest::retry::never())
            .timeout(Duration::from_secs(60))
            .build()
            .map_err(io::Error::other)?;
        let auth = format!("Bearer {local}");
        let app = Router::new().route(
            "/v1/embeddings",
            post(move |headers: HeaderMap, body: Bytes| async move {
                if headers.get("authorization").map(|v| v.as_bytes()) != Some(auth.as_bytes()) {
                    return Err(StatusCode::UNAUTHORIZED);
                }
                forward(client, upstream, key, body).await
            }),
        );
        let (stop, done) = oneshot::channel();
        let task = thread::Builder::new()
            .name("shared-nomic".into())
            .spawn(move || {
                tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()?
                    .block_on(async {
                        let listener = tokio::net::TcpListener::from_std(socket)?;
                        tokio::select! {
                            result=axum::serve(listener,app).into_future()=>result,
                            _=done=>Ok(()),
                        }
                    })
            })?;
        Ok(Self {
            port,
            stop: Some(stop),
            task: Some(task),
        })
    }
    pub fn alive(&self) -> io::Result<()> {
        if self.task.as_ref().is_some_and(|t| t.is_finished()) {
            return Err(io::Error::other("Shared Nomic relay exited"));
        }
        Ok(())
    }
}
impl Drop for Relay {
    fn drop(&mut self) {
        drop(self.stop.take());
        if let Some(task) = self.task.take() {
            let _ = task.join();
        }
    }
}
