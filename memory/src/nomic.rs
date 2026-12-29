//! Process management shared by standalone memory and the bound Nomic server.
use serde_json::Value;
use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream};
use std::os::unix::process::CommandExt;
use std::path::Path;
use std::process::{Child, Command, Stdio};
use std::sync::mpsc::{self, Receiver};
use std::thread;
use std::time::{Duration, Instant};

pub(crate) struct Worker {
    pub(crate) name: &'static str,
    pub(crate) child: Child,
}

impl Worker {
    pub(crate) fn start(name: &'static str, mut cmd: Command) -> io::Result<Self> {
        let parent = std::process::id();
        // SAFETY: only async-signal-safe syscalls between fork and exec.
        unsafe {
            cmd.pre_exec(move || {
                if libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL, 0, 0, 0) != 0 {
                    return Err(io::Error::last_os_error());
                }
                if libc::getppid() as u32 != parent {
                    return Err(io::Error::from_raw_os_error(libc::ESRCH));
                }
                Ok(())
            });
        }
        let child = cmd
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .spawn()
            .map_err(|e| io::Error::other(format!("Cannot start {name} ({e})")))?;
        Ok(Self { name, child })
    }

    pub(crate) fn alive(&mut self) -> io::Result<()> {
        if let Some(status) = self.child.try_wait()? {
            return Err(io::Error::other(format!("{} exited ({status})", self.name)));
        }
        Ok(())
    }
}

impl Drop for Worker {
    fn drop(&mut self) {
        if let Ok(None) = self.child.try_wait() {
            // SAFETY: the PID is owned and unreaped; no other thread waits on it.
            unsafe {
                libc::kill(self.child.id() as i32, libc::SIGTERM);
            }
            let deadline = Instant::now() + Duration::from_secs(2);
            while Instant::now() < deadline {
                if let Ok(Some(_)) = self.child.try_wait() {
                    return;
                }
                thread::sleep(Duration::from_millis(40));
            }
            let _ = self.child.kill();
            let _ = self.child.wait();
        }
    }
}

pub(crate) fn address(port: u16) -> SocketAddr {
    (Ipv4Addr::LOCALHOST, port).into()
}

// Only fixed localhost paths and hex keys enter these requests. No redirects,
// environment proxies or response bodies are propagated to the UI.
pub(crate) fn probe_http(port: u16, path: &str, key: Option<&str>) -> io::Result<(u16, Value)> {
    let mut s = TcpStream::connect_timeout(&address(port), Duration::from_millis(300))?;
    s.set_read_timeout(Some(Duration::from_secs(3)))?;
    s.set_write_timeout(Some(Duration::from_secs(1)))?;
    let header = key
        .map(|k| format!("x-api-key: {k}\r\n"))
        .unwrap_or_default();
    // llama-server exposes /health and /v1/models publicly even when auth is active.
    let (method, body) = if path == "/v1/embeddings" {
        ("POST", r#"{"input":"x"}"#)
    } else {
        ("GET", "")
    };
    let n = body.len();
    write!(
        s,
        "{method} {path} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n{header}Connection: close\r\nContent-Type: application/json\r\nContent-Length: {n}\r\n\r\n{body}"
    )?;
    let mut text = String::new();
    s.take(16384).read_to_string(&mut text)?;
    let (headers, body) = text
        .split_once("\r\n\r\n")
        .ok_or_else(|| io::Error::other("Missing health headers"))?;
    let status = headers
        .split_whitespace()
        .nth(1)
        .and_then(|v| v.parse().ok())
        .ok_or_else(|| io::Error::other("Missing health status"))?;
    Ok((status, serde_json::from_str(body).unwrap_or_default()))
}

pub(crate) fn ready(worker: &mut Worker, port: u16, stop: &Receiver<()>) -> io::Result<bool> {
    let deadline = Instant::now() + Duration::from_secs(60);
    while Instant::now() < deadline {
        worker.alive()?;
        if stop.recv_timeout(Duration::from_millis(100)).is_ok() {
            return Ok(false);
        }
        if matches!(probe_http(port, "/health", None), Ok((200, _))) {
            worker.alive()?;
            return Ok(true);
        }
    }
    Err(io::Error::other(format!(
        "{} on port {port} did not become ready",
        worker.name
    )))
}

pub(crate) fn executable(bin: &Path, files: &Path, name: &str) -> Command {
    let mut cmd = Command::new(bin.join(name));
    cmd.current_dir(files)
        .env_clear()
        .stderr(Stdio::null())
        .env("HOME", files)
        .env("TMPDIR", std::env::temp_dir());
    cmd
}

pub(crate) fn launch(
    bin: &Path,
    files: &Path,
    embed: &str,
    npu: bool,
    stop: &Receiver<()>,
) -> io::Result<Option<(Worker, u16)>> {
    let embed_port = TcpListener::bind(address(0))?.local_addr()?.port();
    let mut llama_cmd = if npu {
        let mut cmd = executable(bin, files, "libfast.so");
        cmd.env(
            "LD_LIBRARY_PATH",
            format!("{}:/system/lib64:/vendor/lib64", bin.display()),
        )
        .env("ADSP_LIBRARY_PATH", bin)
        .env("GGML_HEXAGON_LIBHTP_DIR", bin)
        .args(["--device", "HTP0", "-ngl", "99", "-lv", "4"])
        .stderr(Stdio::piped());
        cmd
    } else {
        let mut cmd = executable(bin, files, "libcpu.so");
        if !bin.join("libfast.so").is_file() && bin.join("libllama.so").is_file() {
            cmd.env(
                "LD_LIBRARY_PATH",
                format!("{}:/system/lib64:/vendor/lib64", bin.display()),
            );
        }
        cmd
    };
    llama_cmd
        .env("LLAMA_API_KEY", embed)
        .args([
            "-m",
            "nomic-q8.gguf",
            "--embedding",
            "--pooling",
            "mean",
            "-c",
            "2048",
            "-b",
            "2048",
            "-ub",
            "2048",
            "-t",
            "3",
            "--host",
            "127.0.0.1",
            "--port",
        ])
        .arg(embed_port.to_string());
    let mut llama = Worker::start("Nomic", llama_cmd)?;
    // The device flag is only a request. Require both the full layer count
    // and a real HTP model allocation before reporting NPU use.
    let (tx, offload) = mpsc::channel();
    if let Some(stderr) = llama.child.stderr.take() {
        thread::spawn(move || {
            let mut reader = BufReader::new(stderr);
            let (mut layers, mut htp) = (false, false);
            for line in reader.by_ref().lines().map_while(Result::ok) {
                layers |= line.contains("offloaded 13/13 layers");
                htp |= line.contains("HTP0 model buffer size");
                if layers && htp {
                    let _ = tx.send(());
                    break;
                }
            }
            let _ = io::copy(&mut reader, &mut io::sink());
        });
    }
    if !ready(&mut llama, embed_port, stop)? {
        return Ok(None);
    }
    if npu && offload.recv_timeout(Duration::from_secs(1)).is_err() {
        return Err(io::Error::other("HTP0 full offload unconfirmed"));
    }
    if probe_http(embed_port, "/v1/embeddings", None)?.0 != 401 {
        return Err(io::Error::other(
            "Embedding server did not reject an anonymous request",
        ));
    }

    Ok(Some((llama, embed_port)))
}
