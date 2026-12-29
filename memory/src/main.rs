//! Own the memory and embedding processes for the lifetime of the Android service.
mod folder;
mod idle;
mod index;
mod nomic;
mod resources;
mod restore;
mod shared;
use nomic::{Worker, address, executable, launch, probe_http, ready};
use sha2::{Digest, Sha256};
use std::fs::{File, OpenOptions};
use std::io::{self, Read, Write};
use std::net::TcpListener;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::process::ExitCode;
use std::sync::mpsc::{self, Receiver};
use std::thread;
use std::time::Duration;

const PORT: u16 = 17301;
const MODEL: &str = "nomic-embed-text";

fn secret() -> io::Result<String> {
    let mut bytes = [0; 32];
    File::open("/dev/urandom")?.read_exact(&mut bytes)?;
    Ok(bytes.iter().map(|n| format!("{n:02x}")).collect())
}

fn key(path: &Path) -> io::Result<String> {
    if !path.try_exists()? {
        // Serialize first launch and publish only a complete key. An interrupted
        // write leaves a private pending file, never a partial live credential.
        let lock = OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(false)
            .mode(0o600)
            .open(path.with_extension("lock"))?;
        lock.lock()?;
        if !path.try_exists()? {
            let pending = path.with_extension("pending");
            let mut file = OpenOptions::new()
                .write(true)
                .create(true)
                .truncate(true)
                .mode(0o600)
                .custom_flags(libc::O_NOFOLLOW)
                .open(&pending)?;
            file.write_all(secret()?.as_bytes())?;
            file.sync_all()?;
            std::fs::rename(pending, path)?;
        }
    }
    let value = std::fs::read_to_string(path)?;
    if value.len() != 64 || !value.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(io::Error::other(
            "Invalid local client key. Existing keys were preserved.",
        ));
    }
    Ok(value)
}

#[test]
fn interrupted_first_start_and_concurrent_key_creation() -> io::Result<()> {
    let root = std::env::temp_dir().join(format!("key-check-{}", secret()?));
    std::fs::create_dir(&root)?;
    let path = root.join("test.key");
    std::fs::write(path.with_extension("pending"), b"incomplete")?;
    let values = thread::scope(|s| {
        let workers: Vec<_> = (0..4).map(|_| s.spawn(|| key(&path))).collect();
        workers
            .into_iter()
            .map(|w| w.join().unwrap())
            .collect::<io::Result<Vec<_>>>()
    })?;
    assert!(values.iter().all(|v| v == &values[0] && v.len() == 64));
    assert!(!path.with_extension("pending").exists());
    std::fs::write(&path, b"invalid")?;
    assert!(key(&path).is_err());
    assert_eq!(std::fs::read(&path)?, b"invalid");
    std::fs::remove_file(path.with_extension("lock"))?;
    std::fs::remove_file(path)?;
    std::fs::remove_dir(root)
}

fn hash(key: &str) -> String {
    format!("{:x}", Sha256::digest(key.as_bytes()))
}

fn import_profiles(files: &Path) -> io::Result<Vec<(String, String)>> {
    let dir = files.join("imports");
    if !dir.exists() {
        return Ok(Vec::new());
    }
    let mut profiles = Vec::new();
    for entry in std::fs::read_dir(dir)? {
        let entry = entry?;
        let name = entry.file_name();
        let Some(alias) = name.to_str() else { continue };
        if !entry.file_type()?.is_dir() || !valid_alias(alias) {
            continue;
        }
        profiles.push((
            format!("import-{alias}"),
            key(&entry.path().join("writer.key"))?,
        ));
    }
    Ok(profiles)
}

fn valid_alias(alias: &str) -> bool {
    !alias.is_empty()
        && alias.len() <= 32
        && alias
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
}

#[derive(Clone)]
struct Profile {
    // Primary, two secondary folder writers, and the assistant, in UI order.
    scopes: [String; 4],
    repos: [String; 3],
}

impl Profile {
    fn load() -> io::Result<Self> {
        use std::env::{VarError::NotPresent, var};
        match (var("MEMORY_SCOPES"), var("MEMORY_REPOS")) {
            (Err(NotPresent), Err(NotPresent)) => Self::parse(
                "notes,project-one,project-two,assistant",
                "notes,project-one,project-two",
            ),
            (Ok(scopes), Ok(repos)) => Self::parse(&scopes, &repos),
            _ => Err(io::Error::other("Incomplete or invalid memory profile")),
        }
    }

    fn parse(scopes: &str, repos: &str) -> io::Result<Self> {
        fn names<const N: usize>(list: &str) -> io::Result<[String; N]> {
            let mut used = std::collections::HashSet::new();
            for id in list.split(',') {
                if !mem0ri4n::domain::is_valid_scope(id)
                    || !id.as_bytes()[0].is_ascii_lowercase()
                    || !used.insert(id)
                {
                    return Err(io::Error::other("Invalid or duplicate memory profile ID"));
                }
            }
            list.split(',')
                .map(String::from)
                .collect::<Vec<_>>()
                .try_into()
                .map_err(|_| io::Error::other("Wrong number of memory profile IDs"))
        }
        let scopes: [String; 4] = names(scopes)?;
        if scopes
            .iter()
            .any(|id| id == "health-probe" || id.starts_with("import-"))
        {
            return Err(io::Error::other("Reserved memory scope"));
        }
        Ok(Self {
            scopes,
            repos: names(repos)?,
        })
    }
}

#[test]
fn rejects_ambiguous_or_reserved_ids() {
    for scopes in [
        "a,b,c",
        "a,b,c,d,e",
        "a,,c,d",
        "a,b,c,a",
        "a,b,c,d:r=a",
        "a,b,health-probe,d",
        "a,b,c,import-x",
        "0,b,c,d",
    ] {
        assert!(Profile::parse(scopes, "one,two,three").is_err());
    }
    for repos in ["one,two", "one,two,two", "one,two,../three"] {
        assert!(Profile::parse("a,b,c,d", repos).is_err());
    }
}

fn grants(
    profile: &Profile,
    assistant_key: &str,
    folder_keys: [&str; 3],
    probe: &str,
    profiles: &[(String, String)],
) -> io::Result<String> {
    let [primary, first, second, assistant] = &profile.scopes;
    let [primary_key, first_key, second_key] = folder_keys;
    let mut reads = String::new();
    let mut writers = String::new();
    let mut used =
        std::collections::HashSet::from([assistant_key, primary_key, first_key, second_key, probe]);
    if used.len() != 5 {
        return Err(io::Error::other("Client keys must differ"));
    }
    for (scope, writer) in profiles {
        if !scope.strip_prefix("import-").is_some_and(valid_alias) || !used.insert(writer) {
            return Err(io::Error::other("Invalid import profile or repeated key"));
        }
        reads.push_str(&format!(",{scope}"));
        writers.push_str(&format!(";{}:w={scope}", hash(writer)));
    }
    Ok(format!(
        "{}:w={assistant}:r={primary},{first},{second}{reads};{}:w={primary}:r={first},{second},{assistant}{reads};{}:w={first};{}:w={second};{}:r=health-probe{writers}",
        hash(assistant_key),
        hash(primary_key),
        hash(first_key),
        hash(second_key),
        hash(probe)
    ))
}

#[test]
fn shared_reads_and_separate_writers() {
    let profile = Profile::parse("journal,red,blue,agent", "a,b,c").unwrap();
    let spec = |profiles: &[(String, String)]| {
        grants(
            &profile,
            "bot",
            ["client", "first", "second"],
            "probe",
            profiles,
        )
    };
    let initial = mem0ri4n::auth::KeyMap::parse(&spec(&[]).unwrap()).unwrap();
    assert_eq!(initial.resolve("client").unwrap().read_scopes.len(), 4);
    let profiles = [
        ("import-one".into(), "key1".into()),
        ("import-two".into(), "key2".into()),
    ];
    let keys = mem0ri4n::auth::KeyMap::parse(&spec(&profiles).unwrap()).unwrap();
    for (key, write) in [("bot", "agent"), ("client", "journal")] {
        let client = keys.resolve(key).unwrap();
        assert_eq!(client.write_scope.as_deref(), Some(write));
        assert_eq!(client.default_reads(), [write]);
        let mut reads = client.read_scopes.clone();
        reads.sort();
        assert_eq!(
            reads,
            [
                "agent",
                "blue",
                "import-one",
                "import-two",
                "journal",
                "red"
            ]
        );
    }
    for (key, scope) in [
        ("first", "red"),
        ("second", "blue"),
        ("key1", "import-one"),
        ("key2", "import-two"),
    ] {
        let writer = keys.resolve(key).unwrap();
        assert_eq!(writer.write_scope.as_deref(), Some(scope));
        assert_eq!(writer.read_scopes, [scope]);
        assert!(writer.share_scope.is_none());
    }
    assert!(keys.resolve("probe").unwrap().write_scope.is_none());
    assert!(spec(&[("import-x:r=journal".into(), "key".into())]).is_err());
    assert!(spec(&[("import-x".into(), "bot".into())]).is_err());
}

fn supervise(bin: &Path, files: &Path, check: bool, profile: &Profile) -> io::Result<()> {
    if let Some(changes) = std::env::var_os("MEMORY_REPLACEMENTS") {
        folder::apply_replacements(files, profile, &changes.to_string_lossy())
            .map_err(|_| io::Error::other("Could not reset the previous folder index"))?;
    }
    let (tx, stop) = mpsc::channel();
    if !check {
        thread::spawn(move || {
            let _ = io::copy(&mut io::stdin().lock(), &mut io::sink());
            let _ = tx.send(());
        });
    }
    if let Some(shared) = shared_endpoint()? {
        println!("Connecting to Nano Server for Nomic Q8");
        return serve(
            bin,
            files,
            profile,
            check,
            &stop,
            None,
            &mut false,
            Some(shared),
        );
    }
    let has_htp = bin.join("libfast.so").is_file();
    println!(
        "Loading Nomic Q8 on {}",
        if has_htp { "Hexagon" } else { "CPU" }
    );
    let mut serving = false;
    match serve(bin, files, profile, check, &stop, None, &mut serving, None) {
        Ok(()) => Ok(()),
        // A running MCP server lost its process. Let Android relaunch the
        // supervisor and its folder listener instead of changing accelerator.
        Err(e) if serving || !has_htp => Err(e),
        Err(e) => {
            println!("Retrying with CPU after service error ({e})");
            serve(
                bin,
                files,
                profile,
                check,
                &stop,
                Some(e),
                &mut serving,
                None,
            )
        }
    }
}

fn shared_endpoint() -> io::Result<Option<(u16, String)>> {
    let (port, key) = (std::env::var("NOMIC_PORT"), std::env::var("NOMIC_TOKEN"));
    if port.is_err() && key.is_err() {
        return Ok(None);
    }
    let port = port
        .ok()
        .and_then(|s| s.parse::<u16>().ok())
        .filter(|p| *p > 0);
    let key = key
        .ok()
        .filter(|v| v.len() == 64 && v.bytes().all(|c| c.is_ascii_hexdigit()));
    port.zip(key)
        .map(Some)
        .ok_or_else(|| io::Error::other("Invalid shared Nomic configuration"))
}

fn serve(
    bin: &Path,
    files: &Path,
    profile: &Profile,
    check: bool,
    stop: &Receiver<()>,
    fallback: Option<io::Error>,
    serving: &mut bool,
    shared: Option<(u16, String)>,
) -> io::Result<()> {
    let guard = TcpListener::bind(address(if check { 0 } else { PORT }))
        .map_err(|e| io::Error::other(format!("MCP port {PORT} unavailable ({e})")))?;
    // Key filenames stay stable when display names or repository labels change.
    let assistant_key = key(&files.join("claw.key"))?;
    let primary_key = key(&files.join("home.key"))?;
    let port = guard.local_addr()?.port();
    // Use a transient, read-only empty scope for the authenticated embedding probe.
    let probe = secret()?;
    // The two additional writers never leave this supervisor. Client keys
    // share read access while retaining distinct single-scope write access.
    let first_key = secret()?;
    let second_key = secret()?;
    let profiles = import_profiles(files)?;
    let grants = grants(
        profile,
        &assistant_key,
        [&primary_key, &first_key, &second_key],
        &probe,
        &profiles,
    )?;
    let npu = fallback.is_none() && bin.join("libfast.so").is_file();
    let embed = secret()?;
    let (gateway, relay, embed_port) = if let Some((port, key)) = shared {
        let relay = shared::Relay::start(port, key, embed.clone())?;
        let port = relay.port;
        (None, Some(relay), port)
    } else {
        let Some(initial) = launch(bin, files, &embed, npu, stop)? else {
            return Ok(());
        };
        let gateway = idle::Gateway::start(bin, files, embed.clone(), npu, initial)?;
        let port = gateway.port;
        (Some(gateway), None, port)
    };
    println!("Checking database and embeddings");
    let mut mem_cmd = executable(bin, files, "libmem0ri4n.so");
    mem_cmd
        .env("MEM0RI4N_KEYS", grants)
        .env("MEMORY_PRIMARY_SCOPE", &profile.scopes[0])
        .env("MEM0RI4N_BIND", "127.0.0.1")
        .env("MEM0RI4N_PORT", port.to_string())
        .env("MEM0RI4N_DB_PATH", files.join("mem0ri4n.db"))
        .env("EMBEDDING_PROVIDER", "openai-compatible")
        .env("EMBEDDING_MODEL", MODEL)
        .env("EMBEDDING_DOC_PREFIX", "search_document: ")
        .env("EMBEDDING_QUERY_PREFIX", "search_query: ")
        .env(
            "OPENAI_BASE_URL",
            format!("http://127.0.0.1:{embed_port}/v1"),
        )
        .env("OPENAI_API_KEY", &embed);
    drop(guard);
    let mut mem = Worker::start("mem0ri4n", mem_cmd)?;
    if !ready(&mut mem, port, stop)? {
        return Ok(());
    }
    if probe_http(port, "/health?probe=1", None)?.0 != 401 {
        return Err(io::Error::other(
            "Memory server did not reject an anonymous probe",
        ));
    }
    let (status, response) = probe_http(port, "/health?probe=1", Some(&probe))?;
    if status != 200
        || response["embedding"]["ok"] != true
        || response["embedding"]["model"] != MODEL
    {
        return Err(io::Error::other(format!(
            "Embedding probe failed (HTTP {status})"
        )));
    }
    mem.alive()?;
    if let Some(gateway) = &gateway {
        gateway.maintain()?;
    }
    let engine = match fallback {
        _ if gateway.is_none() => "Nano Server (shared Nomic Q8)".to_owned(),
        Some(reason) => format!("CPU fallback ({reason})"),
        None if !npu => "CPU".to_owned(),
        None => "Hexagon NPU (HTP0, 13/13 layers)".to_owned(),
    };
    if check {
        println!("Ready on {engine}. Check passed. Embeddings and access controls responded.");
        return Ok(());
    }

    *serving = true;
    folder::listen(
        files,
        profile.clone(),
        [primary_key, first_key, second_key],
        embed_port,
        embed,
    )?;
    let _watch = resources::watch(
        mem.child.id(),
        gateway.as_ref().map(|g| g.pid.clone()).unwrap_or_default(),
        files,
    );
    println!("Ready on {engine} at http://127.0.0.1:{PORT}/mcp");
    while stop.recv_timeout(Duration::from_secs(1)).is_err() {
        mem.alive()?;
        if let Some(relay) = &relay {
            relay.alive()?;
        }
        if let Some(gateway) = &gateway {
            gateway.maintain()?;
        }
    }
    Ok(())
}

fn main() -> ExitCode {
    // Apply private permissions to the server's SQLite, WAL and journal files.
    // SAFETY: this is a standalone process, before any worker or thread starts.
    unsafe {
        libc::umask(0o077);
    }
    let args: Vec<_> = std::env::args_os().skip(1).collect();
    let profile = match Profile::load() {
        Ok(profile) => profile,
        Err(e) => {
            println!("Memory stopped. {e}");
            return ExitCode::FAILURE;
        }
    };
    if args.len() == 3 && args[2] == "restore" {
        return match restore::run(&PathBuf::from(&args[1]), &profile.scopes[3]) {
            Ok(n) => {
                println!("Imported {n} private memories");
                ExitCode::SUCCESS
            }
            Err(_) => {
                println!("Cannot import. Check the archive and make sure private memory is empty.");
                ExitCode::FAILURE
            }
        };
    }
    if args.len() != 3 || !(args[2] == "run" || args[2] == "check") {
        println!("Expected nativeLibraryDir, filesDir and run or check");
        return ExitCode::FAILURE;
    }
    let bin = PathBuf::from(&args[0]);
    let files = PathBuf::from(&args[1]);
    match supervise(&bin, &files, args[2] == "check", &profile) {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            println!("Memory stopped. {e}");
            ExitCode::FAILURE
        }
    }
}
