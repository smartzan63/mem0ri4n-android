//! Bound server. No database or memory credentials in this process.
#[path = "../idle.rs"]
mod idle;
#[path = "../nomic.rs"]
mod nomic;
use nomic::{Worker, address, launch};
use std::io;
use std::path::PathBuf;
use std::sync::mpsc;
use std::time::Duration;

fn main() -> io::Result<()> {
    let bin = PathBuf::from(
        std::env::args_os()
            .nth(1)
            .ok_or_else(|| io::Error::other("Missing library directory"))?,
    );
    let files = std::env::current_dir()?;
    let token = std::env::var("NOMIC_TOKEN").map_err(|_| io::Error::other("Missing token"))?;
    if token.len() != 64 || !token.bytes().all(|c| c.is_ascii_hexdigit()) {
        return Err(io::Error::other("Invalid token"));
    }
    let (tx, rx) = mpsc::channel();
    std::thread::spawn(move || {
        let _ = io::copy(&mut io::stdin().lock(), &mut io::sink());
        let _ = tx.send(());
    });
    let (npu, initial) = match launch(&bin, &files, &token, true, &rx) {
        Ok(initial) => (true, initial),
        Err(_) => (false, launch(&bin, &files, &token, false, &rx)?),
    };
    let Some(initial) = initial else {
        return Ok(());
    };
    let gateway = idle::Gateway::start(&bin, &files, token, npu, initial)?;
    println!(
        "READY {} {}",
        gateway.port,
        if npu { "HTP0" } else { "CPU" }
    );
    let mut previous = None;
    while rx.recv_timeout(Duration::from_secs(1)).is_err() {
        gateway.maintain()?;
        let stats = *gateway.stats.lock().unwrap();
        let loaded = gateway.pid.load(std::sync::atomic::Ordering::Relaxed) != 0;
        if previous != Some((stats, loaded)) {
            let backend = if !loaded { "IDLE" } else if stats.npu { "HTP0" } else { "CPU" };
            println!("STATS {backend} {} {}", stats.requests, stats.elapsed_us);
            previous = Some((stats, loaded));
        }
    }
    Ok(())
}
