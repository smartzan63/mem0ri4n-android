//! Own the memory and embedding processes for the lifetime of the Android service.
mod archive;
mod backup;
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
const MODEL: &str = "embeddinggemma-2-q4";
const PREFIX: &str = "title: none | text: ";
const FOLDERS: usize = 16;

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
struct Folder {
    scope: String,
    repo: String,
    // Which of the two clients may read it.
    local: bool,
    assistant: bool,
}

#[derive(Clone)]
struct Profile {
    // In UI order. The first is the primary folder, where the local key writes.
    folders: Vec<Folder>,
    assistant: String,
}

/// Scopes with another owner: the health check and personal imports.
fn reserved(scope: &str) -> bool {
    !mem0ri4n::domain::is_valid_scope(scope)
        || scope == "health-probe"
        || scope.starts_with("import-")
}

impl Profile {
    fn load() -> io::Result<Self> {
        use std::env::{VarError::NotPresent, var};
        let readers = var("MEMORY_READERS").ok();
        match (var("MEMORY_SCOPES"), var("MEMORY_REPOS")) {
            (Err(NotPresent), Err(NotPresent)) => Self::parse("notes,assistant", "notes", None),
            (Ok(scopes), Ok(repos)) => Self::parse(&scopes, &repos, readers.as_deref()),
            _ => Err(io::Error::other("Incomplete or invalid memory profile")),
        }
    }

    /// Scopes end with the assistant. Readers name the clients of each folder:
    /// `l` local, `a` assistant, `la` both, `-` none. Without a list, both read.
    fn parse(scopes: &str, repos: &str, readers: Option<&str>) -> io::Result<Self> {
        fn names(list: &str) -> io::Result<Vec<String>> {
            let mut used = std::collections::HashSet::new();
            for id in list.split(',') {
                if !mem0ri4n::domain::is_valid_scope(id)
                    || !id.as_bytes()[0].is_ascii_lowercase()
                    || !used.insert(id)
                {
                    return Err(io::Error::other("Invalid or duplicate memory profile ID"));
                }
            }
            Ok(list.split(',').map(String::from).collect())
        }
        let mut scopes = names(scopes)?;
        if scopes.iter().any(|id| reserved(id)) {
            return Err(io::Error::other("Reserved memory scope"));
        }
        let assistant = scopes.pop().unwrap_or_default();
        let repos = names(repos)?;
        let readers: Vec<_> = match readers {
            Some(list) => list.split(',').collect(),
            None => vec!["la"; repos.len()],
        };
        if scopes.len() != repos.len()
            || scopes.len() != readers.len()
            || !(1..=FOLDERS).contains(&scopes.len())
        {
            return Err(io::Error::other("Wrong number of memory profile IDs"));
        }
        if !readers.iter().all(|r| matches!(*r, "la" | "l" | "a" | "-"))
            || !readers[0].contains('l')
        {
            return Err(io::Error::other("Invalid folder access"));
        }
        let folders = scopes
            .into_iter()
            .zip(repos)
            .zip(readers)
            .map(|((scope, repo), readers)| Folder {
                scope,
                repo,
                local: readers.contains('l'),
                assistant: readers.contains('a'),
            })
            .collect();
        Ok(Self { folders, assistant })
    }
}

#[test]
fn accepts_1_to_16_folders_and_rejects_ambiguous_or_reserved_ids() {
    let list = |n: usize| (0..n).map(|i| format!("f{i}")).collect::<Vec<_>>().join(",");
    for n in [1, 3, 16] {
        let profile = Profile::parse(&format!("{},agent", list(n)), &list(n), None).unwrap();
        assert_eq!((profile.folders.len(), &*profile.assistant), (n, "agent"));
    }
    assert!(Profile::parse(&format!("{},agent", list(17)), &list(17), None).is_err());
    assert!(Profile::parse("agent", "", None).is_err());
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
        assert!(Profile::parse(scopes, "one,two,three", None).is_err());
    }
    for repos in ["one,two", "one,two,two", "one,two,../three"] {
        assert!(Profile::parse("a,b,c,d", repos, None).is_err());
    }
    for readers in ["la,la", "la,la,x", "a,la,la", "-,la,la", "la,,la", ""] {
        assert!(Profile::parse("a,b,c,d", "a,b,c", Some(readers)).is_err());
    }
}

/// `writers` holds the local client key, then one internal key per other folder.
fn grants(
    profile: &Profile,
    assistant_key: &str,
    writers: &[String],
    probe: &str,
    profiles: &[(String, String)],
) -> io::Result<String> {
    if writers.len() != profile.folders.len() {
        return Err(io::Error::other("Wrong number of folder keys"));
    }
    let mut used = std::collections::HashSet::from([assistant_key, probe]);
    if used.len() != 2 || !writers.iter().all(|key| used.insert(key)) {
        return Err(io::Error::other("Client keys must differ"));
    }
    let mut imports = Vec::new();
    let mut entries = Vec::new();
    for (scope, writer) in profiles {
        if !scope.strip_prefix("import-").is_some_and(valid_alias) || !used.insert(writer) {
            return Err(io::Error::other("Invalid import profile or repeated key"));
        }
        imports.push(scope.as_str());
        entries.push(format!("{}:w={scope}", hash(writer)));
    }
    let [primary, others @ ..] = &profile.folders[..] else {
        return Err(io::Error::other("No folder"));
    };
    for (folder, writer) in others.iter().zip(&writers[1..]) {
        entries.push(format!("{}:w={}", hash(writer), folder.scope));
    }
    let shared = |allowed: fn(&Folder) -> bool, from: &[Folder]| -> Vec<String> {
        let folders = from.iter().filter(|f| allowed(f)).map(|f| f.scope.clone());
        folders.chain(imports.iter().map(|s| (*s).into())).collect()
    };
    let mut assistant_reads = shared(|f| f.assistant, &profile.folders);
    // A key always reads its own scope. Naming it keeps the list from being empty.
    assistant_reads.push(profile.assistant.clone());
    let mut local_reads = shared(|f| f.local, others);
    local_reads.push(profile.assistant.clone());
    entries.push(format!(
        "{}:w={}:r={}",
        hash(assistant_key),
        profile.assistant,
        assistant_reads.join(",")
    ));
    entries.push(format!(
        "{}:w={}:r={}",
        hash(&writers[0]),
        primary.scope,
        local_reads.join(",")
    ));
    entries.push(format!("{}:r=health-probe", hash(probe)));
    Ok(entries.join(";"))
}

#[test]
fn shared_reads_and_separate_writers() {
    let writers = ["client", "first", "second"].map(String::from);
    let spec = |readers, profiles: &[(String, String)]| {
        let profile = Profile::parse("journal,red,blue,agent", "a,b,c", readers).unwrap();
        grants(&profile, "bot", &writers, "probe", profiles)
    };
    let initial = mem0ri4n::auth::KeyMap::parse(&spec(None, &[]).unwrap()).unwrap();
    assert_eq!(initial.resolve("client").unwrap().read_scopes.len(), 4);
    let profiles = [
        ("import-one".into(), "key1".into()),
        ("import-two".into(), "key2".into()),
    ];
    let imports = ["import-one", "import-two"];
    // The switches, then what the assistant and the local client may read.
    for (readers, bot, client) in [
        (None, &["blue", "journal", "red"][..], &["blue", "red"][..]),
        (Some("la,la,la"), &["blue", "journal", "red"], &["blue", "red"]),
        (Some("la,l,a"), &["blue", "journal"], &["red"]),
        (Some("l,-,-"), &[], &[]),
    ] {
        let keys = mem0ri4n::auth::KeyMap::parse(&spec(readers, &profiles).unwrap()).unwrap();
        for (key, write, folders) in [("bot", "agent", bot), ("client", "journal", client)] {
            let client = keys.resolve(key).unwrap();
            assert_eq!(client.write_scope.as_deref(), Some(write));
            assert_eq!(client.default_reads(), [write]);
            let mut reads = client.read_scopes.clone();
            reads.sort();
            let mut expected = [folders, &imports, &["agent"]].concat();
            if key == "client" {
                expected.push("journal");
            }
            expected.sort_unstable();
            assert_eq!(reads, expected, "{readers:?} {key}");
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
    }
    assert!(spec(None, &[("import-x:r=journal".into(), "key".into())]).is_err());
    assert!(spec(None, &[("import-x".into(), "bot".into())]).is_err());
    let one = Profile::parse("journal,agent", "a", None).unwrap();
    assert!(grants(&one, "same", &["same".into()], "probe", &[]).is_err());
    assert!(grants(&one, "bot", &[], "probe", &[]).is_err());
    let keys = grants(&one, "bot", &["client".into()], "probe", &[]).unwrap();
    let keys = mem0ri4n::auth::KeyMap::parse(&keys).unwrap();
    assert_eq!(keys.resolve("client").unwrap().read_scopes, ["journal", "agent"]);
}

/// Replaced and removed folders lose their index once, before anything else.
fn apply_changes(files: &Path, profile: &Profile) -> io::Result<()> {
    let get = |name| std::env::var(name).unwrap_or_default();
    folder::apply_changes(
        files,
        profile,
        &get("MEMORY_REPLACEMENTS"),
        &get("MEMORY_REMOVALS"),
    )
    .map_err(|_| io::Error::other("Could not reset the previous folder index"))
}

fn supervise(bin: &Path, files: &Path, check: bool, profile: &Profile) -> io::Result<()> {
    apply_changes(files, profile)?;
    let (tx, stop) = mpsc::channel();
    if !check {
        thread::spawn(move || {
            let _ = io::copy(&mut io::stdin().lock(), &mut io::sink());
            let _ = tx.send(());
        });
    }
    if let Some(shared) = shared_endpoint()? {
        println!("Connecting to Nano Server for EmbeddingGemma 2 Q4");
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
        "Loading EmbeddingGemma 2 Q4 on {}",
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

/// Vectors from two models are not comparable. After a model change, keep a
/// copy of the database and embed every stored memory again, once. Repository
/// sections are replaced by the next index run.
fn reembed(bin: &Path, files: &Path, port: u16, token: &str) -> io::Result<()> {
    let marker = files.join("embedding-model");
    if std::fs::read_to_string(&marker).is_ok_and(|m| m == MODEL) {
        return Ok(());
    }
    let db = files.join("mem0ri4n.db");
    if db.is_file() {
        println!("Updating memories for {MODEL}");
        for suffix in ["", "-wal"] {
            let from = files.join(format!("mem0ri4n.db{suffix}"));
            let to = files.join(format!("mem0ri4n.db.before-{MODEL}{suffix}"));
            if from.is_file() && !to.exists() {
                let part = files.join("mem0ri4n.db.part");
                std::fs::copy(&from, &part)?;
                std::fs::rename(&part, &to)?;
            }
        }
        let status = executable(bin, files, "libmem0ri4n.so")
            .arg("reembed")
            .env("MEM0RI4N_DB_PATH", &db)
            .env("EMBEDDING_PROVIDER", "openai-compatible")
            .env("EMBEDDING_MODEL", MODEL)
            .env("EMBEDDING_DOC_PREFIX", PREFIX)
            .env("OPENAI_BASE_URL", format!("http://127.0.0.1:{port}/v1"))
            .env("OPENAI_API_KEY", token)
            .stdout(std::process::Stdio::null())
            .status()?;
        if !status.success() {
            return Err(io::Error::other(format!("Memory update failed ({status})")));
        }
    }
    std::fs::write(marker, MODEL)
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
    // The additional writers never leave this supervisor. Client keys share
    // read access while retaining distinct single-scope write access.
    let mut writers = vec![primary_key];
    for _ in &profile.folders[1..] {
        writers.push(secret()?);
    }
    let profiles = import_profiles(files)?;
    let grants = grants(profile, &assistant_key, &writers, &probe, &profiles)?;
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
        .env("MEMORY_PRIMARY_SCOPE", &profile.folders[0].scope)
        .env("MEM0RI4N_BIND", "127.0.0.1")
        .env("MEM0RI4N_PORT", port.to_string())
        .env("MEM0RI4N_DB_PATH", files.join("mem0ri4n.db"))
        .env("EMBEDDING_PROVIDER", "openai-compatible")
        .env("EMBEDDING_MODEL", MODEL)
        .env("EMBEDDING_DOC_PREFIX", PREFIX)
        .env("EMBEDDING_QUERY_PREFIX", "task: search result | query: ")
        .env(
            "OPENAI_BASE_URL",
            format!("http://127.0.0.1:{embed_port}/v1"),
        )
        .env("OPENAI_API_KEY", &embed);
    if !check {
        reembed(bin, files, embed_port, &embed)?;
    }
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
        _ if gateway.is_none() => "Nano Server (shared EmbeddingGemma 2 Q4)".to_owned(),
        Some(reason) => format!("CPU fallback ({reason})"),
        None if !npu => "CPU".to_owned(),
        None => "Hexagon NPU (HTP0, 25/25 layers)".to_owned(),
    };
    if check {
        println!("Ready on {engine}. Check passed. Embeddings and access controls responded.");
        return Ok(());
    }

    *serving = true;
    backup::confirm(files)?;
    folder::listen(files, profile.clone(), writers, embed_port, embed)?;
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

/// One-shot work on the database. Data uses stdin and stdout, the result stderr.
fn file_command(files: &Path, profile: &Profile, words: &[&str]) -> anyhow::Result<String> {
    let (input, output) = (io::stdin().lock(), io::stdout().lock());
    match words {
        ["export", scope, tree] => {
            let (_, repo) = folder::destination(profile, scope, tree)?;
            archive::export(&mut backup::open(&files.join("mem0ri4n.db"))?, scope, &repo, output)
        }
        ["import", scope, tree] => {
            let (_, repo) = folder::destination(profile, scope, tree)?;
            // A pending change must not clear the imported index at the next start.
            apply_changes(files, profile)?;
            let path = files.join("mem0ri4n.db");
            drop(mem0ri4n::storage::Store::open(&path.to_string_lossy())?);
            archive::import(&mut backup::open(&path)?, scope, &repo, input)
        }
        ["memories", scope] => Ok(backup::memories(files, scope)?.to_string()),
        ["backup"] => {
            let folders = std::env::var("MEMORY_FOLDER_LIST").unwrap_or_default();
            backup::backup(files, &folders, &mut { output })
        }
        ["stage-backup"] => {
            let (folders, summary) = backup::stage(files, input)?;
            { output }.write_all(folders.as_bytes())?;
            Ok(summary)
        }
        ["restore-backup"] => backup::restore(files).map(|()| "Backup restored".into()),
        ["undo-restore"] => backup::undo(files).map(|()| "Earlier database restored".into()),
        _ => anyhow::bail!("Unknown command"),
    }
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
        return match restore::run(&PathBuf::from(&args[1]), &profile.assistant) {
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
    let words: Vec<_> = args.iter().skip(2).filter_map(|a| a.to_str()).collect();
    if !matches!(words[..], ["run" | "check"] | []) {
        return match file_command(Path::new(&args[1]), &profile, &words) {
            Ok(message) => {
                eprintln!("{message}");
                ExitCode::SUCCESS
            }
            Err(e) => {
                // Name the first cause only. Paths and SQL stay out of the UI.
                eprintln!("{e}");
                ExitCode::FAILURE
            }
        };
    }
    if args.len() != 3 {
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
