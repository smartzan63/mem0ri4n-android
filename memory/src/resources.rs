//! One minute of app-local samples. Keep history in RAM, even with no UI.
use serde_json::json;
use std::collections::VecDeque;
use std::fs;
use std::io::{self, Write};
use std::os::unix::fs::FileTypeExt;
use std::os::unix::net::UnixListener;
use std::path::Path;
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::{
    Arc,
    atomic::{AtomicU32, Ordering},
};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

const PERIOD: Duration = Duration::from_secs(2);

pub struct Watch(Option<(Sender<()>, JoinHandle<()>)>);

impl Drop for Watch {
    fn drop(&mut self) {
        if let Some((tx, worker)) = self.0.take() {
            let _ = tx.send(());
            let _ = worker.join();
        }
    }
}

pub fn watch(mem: u32, llama: Arc<AtomicU32>, files: &Path) -> Watch {
    let path = files.join("resources.sock");
    let (tx, rx) = mpsc::channel();
    let worker = thread::Builder::new()
        .name("resources".into())
        .spawn(move || {
            // Only discard an abandoned socket from this service.
            if fs::symlink_metadata(&path).is_ok_and(|s| s.file_type().is_socket())
                && std::os::unix::net::UnixStream::connect(&path).is_err()
            {
                let _ = fs::remove_file(&path);
            }
            let Ok(socket) = UnixListener::bind(&path) else {
                return;
            };
            let _ = sample(socket, rx, mem, llama);
            let _ = fs::remove_file(path);
        });
    Watch(worker.ok().map(|worker| (tx, worker)))
}

// Linux /proc/<pid>/stat fields 14, 15 and 24. A comm can contain ')' and spaces.
// Count just utime + stime (never cutime/cstime), since each process has its own row.
fn stat(line: &str) -> Option<(u64, u64)> {
    let mut fields = line.rsplit_once(')')?.1.split_whitespace();
    let user = fields.nth(11)?.parse::<u64>().ok()?;
    let system = fields.next()?.parse::<u64>().ok()?;
    let resident = fields.nth(8)?.parse::<u64>().ok()?;
    Some((user + system, resident))
}

fn read(pid: u32) -> Option<(u64, u64)> {
    stat(&fs::read_to_string(format!("/proc/{pid}/stat")).ok()?)
}

fn sample(
    socket: UnixListener,
    rx: Receiver<()>,
    mem: u32,
    llama: Arc<AtomicU32>,
) -> io::Result<()> {
    socket.set_nonblocking(true)?;
    // SAFETY: scalar process and system queries with no pointers.
    let (parent, hz, page) = unsafe {
        (
            libc::getppid() as u32,
            libc::sysconf(libc::_SC_CLK_TCK),
            libc::sysconf(libc::_SC_PAGESIZE),
        )
    };
    if hz <= 0 || page <= 0 {
        return Err(io::Error::other("Missing process counters"));
    }
    let mut pids = vec![mem, std::process::id()];
    if std::env::var("MEMORY_PACKAGE").is_ok_and(|package| {
        !package.is_empty()
            && fs::read(format!("/proc/{parent}/cmdline"))
                .is_ok_and(|name| name.starts_with(format!("{package}\0").as_bytes()))
    }) && read(parent).is_some()
    {
        pids.push(parent);
    }
    let mut history = VecDeque::new();
    let mut previous: Option<(Instant, u64)> = None;
    let start = Instant::now();
    let mut last_pid = 0;
    loop {
        let pid = llama.load(Ordering::Relaxed);
        if pid != last_pid {
            previous = None;
            last_pid = pid;
        }
        let now = Instant::now();
        let totals = pids.iter().chain(Some(&pid).filter(|_| pid != 0)).try_fold(
            (0, 0),
            |(ticks, pages), &pid| {
                let (time, rss) = read(pid)?;
                Some((ticks + time, pages + rss))
            },
        );
        if let Some((ticks, pages)) = totals {
            let cpu = previous.and_then(|(then, count)| {
                let elapsed = now.duration_since(then).as_secs_f64();
                Some(
                    (ticks.checked_sub(count)? as f64 * 1000.0 / hz as f64 / elapsed).round()
                        / 10.0,
                )
            });
            history.push_back((
                now.duration_since(start).as_millis() as u64,
                cpu,
                pages * page as u64 / 1024,
            ));
            previous = Some((now, ticks));
            if history.len() > 31 {
                history.pop_front();
            }
        } else {
            // A missing proc entry must not make a component look idle.
            history.clear();
            previous = None;
        }
        if let Ok((mut client, _)) = socket.accept() {
            let _ = client.set_write_timeout(Some(Duration::from_millis(250)));
            let _ = writeln!(
                client,
                "{}",
                json!({"app": pids.len()==3, "loaded":pid!=0, "samples": history})
            );
        }
        if rx.recv_timeout(PERIOD).is_ok() {
            return Ok(());
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn counts_only_own_ticks_and_resident_pages() {
        let line = "10 (x ) y) S 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25";
        assert_eq!(stat(line), Some((29, 24)));
        assert_eq!(stat("10 (partial) S"), None);
        assert!(read(std::process::id()).unwrap().1 > 0);
    }
}
