// Read the granted tree through the app UID's private document-provider bridge.
use anyhow::{Context, Result, bail, ensure};
use serde_json::{Value, json};
use std::io::{BufRead, BufReader, Read, Write};
use std::os::unix::net::{UnixListener, UnixStream};
use std::path::Path;
use std::thread;
use std::time::Duration;

fn request(
    scope: &str,
    tree: &str,
    op: &str,
    path: &str,
) -> Result<(Value, BufReader<UnixStream>)> {
    let mut stream = UnixStream::connect("folder.sock")?;
    stream.set_read_timeout(Some(Duration::from_secs(30)))?;
    writeln!(
        stream,
        "{}",
        json!({"scope":scope, "tree":tree, "op":op,"path":path})
    )?;
    let mut reader = BufReader::new(stream);
    let mut header = String::new();
    (&mut reader).take(4 * 1024 * 1024).read_line(&mut header)?;
    let value: Value = serde_json::from_str(&header)?;
    if let Some(reason) = value["error"].as_str() {
        bail!("{reason}");
    }
    Ok((value, reader))
}

fn documents(scope: &str, tree: &str, emit: &impl Fn(String)) -> Result<Vec<(String, String)>> {
    let mut dirs = vec![String::new()];
    let mut files = Vec::new();
    let mut scanned = 0;
    while let Some(dir) = dirs.pop() {
        scanned += 1;
        ensure!(
            scanned <= 20_000 && dir.len() < 4096,
            "Folder exceeds scan limits"
        );
        let (mut value, _) = request(scope, tree, "list", &dir)?;
        let entries: Vec<(String, bool)> = serde_json::from_value(value["entries"].take())?;
        for (name, folder) in entries {
            ensure!(
                !name.contains('/') && !matches!(name.as_str(), "" | "." | ".."),
                "Invalid folder entry"
            );
            let path = if dir.is_empty() {
                name.clone()
            } else {
                format!("{dir}/{name}")
            };
            if folder {
                if matches!(
                    name.as_str(),
                    ".git"
                        | ".hg"
                        | ".svn"
                        | ".ssh"
                        | ".gnupg"
                        | ".gradle"
                        | "node_modules"
                        | "target"
                        | "backups"
                        | "comms"
                ) || name.starts_with("restore-private-")
                {
                    continue;
                }
                dirs.push(path);
            } else if name.ends_with(".md") && !matches!(name.as_str(), "index.md" | "INDEX.md") {
                files.push(path);
            }
        }
        ensure!(
            files.len() <= 20_000 && dirs.len() <= 20_000,
            "Folder exceeds scan limits"
        );
        if scanned % 50 == 0 {
            emit(format!(
                "Scanning · {scanned} folders · {} files",
                files.len()
            ));
        }
    }
    let mut docs = Vec::new();
    let mut total = 0;
    for path in &files {
        if docs.len() % 25 == 0 {
            emit(format!(
                "Reading {} of {} files",
                docs.len() + 1,
                files.len()
            ));
        }
        let (v, mut reader) = request(scope, tree, "read", path)?;
        let size = v["size"]
            .as_u64()
            .ok_or_else(|| anyhow::anyhow!("Unknown file size"))?;
        ensure!(size <= 8 * 1024 * 1024, "Markdown file exceeds 8 MiB");
        total += size;
        ensure!(
            total <= 64 * 1024 * 1024,
            "Markdown exceeds 64 MiB per folder"
        );
        let mut bytes = vec![0; size as usize];
        reader.read_exact(&mut bytes)?;
        docs.push((path.clone(), String::from_utf8(bytes)?));
    }
    Ok(docs)
}

/// Delete one derived index. Files and saved memories are never touched.
pub fn clear(tx: &rusqlite::Transaction, scope: &str, repo: &str) -> Result<()> {
    for table in ["repo_sections", "repo_files", "folder_graphs"] {
        tx.execute(
            &format!("DELETE FROM {table} WHERE scope=? AND repo=?"),
            (scope, repo),
        )?;
    }
    tx.execute(
        "DELETE FROM meta WHERE substr(key,1,length(?1))=?1",
        [format!("repo_index:{scope}:{repo}:")],
    )?;
    Ok(())
}

/// Every repository ID with index data in a scope.
fn indexed(tx: &rusqlite::Transaction, scope: &str) -> Result<Vec<String>> {
    let mut query = tx.prepare(
        "SELECT repo FROM repo_sections WHERE scope=?1
         UNION SELECT repo FROM repo_files WHERE scope=?1
         UNION SELECT repo FROM folder_graphs WHERE scope=?1
         UNION SELECT substr(rest,1,instr(rest,':')-1) FROM
           (SELECT substr(key,length(?2)+1) AS rest FROM meta WHERE substr(key,1,length(?2))=?2)",
    )?;
    Ok(query
        .query_map((scope, format!("repo_index:{scope}:")), |row| row.get(0))?
        .collect::<rusqlite::Result<_>>()?)
}

fn valid_nonce(nonce: &str) -> bool {
    nonce.len() == 36 && nonce.bytes().all(|c| c.is_ascii_hexdigit() || c == b'-')
}

fn valid_tree(tree: &str) -> bool {
    tree.len() == 20 && tree.bytes().all(|c| c.is_ascii_hexdigit())
}

// The app commits a token with each replaced or removed folder. Clear only
// derived index data, before any client can connect. Persist the token in the
// same transaction so a restart never clears a new index.
pub fn apply_changes(
    files: &Path,
    profile: &crate::Profile,
    changes: &str,
    removals: &str,
) -> Result<()> {
    // One entry per folder, or nothing at all.
    let tokens: Vec<_> = changes.split(',').collect();
    ensure!(changes.is_empty() || tokens.len() == profile.folders.len());
    let removals: Vec<_> = removals.split(',').filter(|r| !r.is_empty()).collect();
    if removals.is_empty() && tokens.iter().all(|token| token.is_empty()) {
        return Ok(());
    }
    let path = files.join("mem0ri4n.db");
    // Changes may be requested before the first launch after an upgrade.
    drop(mem0ri4n::storage::Store::open(
        path.to_str().context("Invalid database path")?,
    )?);
    let mut db =
        rusqlite::Connection::open_with_flags(path, rusqlite::OpenFlags::SQLITE_OPEN_READ_WRITE)?;
    db.busy_timeout(Duration::from_secs(5))?;
    let tx = db.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
    let mut changed = false;
    // True once per token.
    let mut fresh = |marker: &str, token: &str| -> Result<bool> {
        let n = tx.execute(
            "INSERT INTO meta(key,value) VALUES(?,?) ON CONFLICT(key)
             DO UPDATE SET value=excluded.value WHERE value<>excluded.value",
            (marker, token),
        )?;
        changed |= n > 0;
        Ok(n > 0)
    };
    // Removals come first: the same ID may already belong to a new folder.
    for removal in removals {
        let (scope, nonce) = removal.split_once(':').context("Missing removal ID")?;
        ensure!(valid_nonce(nonce) && !crate::reserved(scope) && scope != profile.assistant);
        ensure!(scope != profile.folders[0].scope);
        if fresh(&format!("android_folder_removed:{scope}"), nonce)? {
            for repo in indexed(&tx, scope)? {
                clear(&tx, scope, &repo)?;
            }
        }
    }
    for (index, token) in tokens.into_iter().enumerate() {
        if token.is_empty() {
            continue;
        }
        let (nonce, tree) = token.split_once(':').context("Missing tree ID")?;
        ensure!(valid_nonce(nonce) && valid_tree(tree));
        let crate::Folder { scope, repo, .. } = &profile.folders[index];
        if !fresh(&format!("android_folder_change:{scope}"), token)? {
            continue;
        }
        if index > 0 {
            clear(&tx, scope, repo)?;
            continue;
        }
        // The optional Git index shares this scope but has its own ID.
        let current = format!("folder-{tree}");
        for id in indexed(&tx, scope)? {
            if id != *repo && id != current && id.strip_prefix("folder-").is_some_and(valid_tree) {
                clear(&tx, scope, &id)?;
            }
        }
    }
    if changed {
        tx.execute(
            "INSERT INTO meta(key,value) VALUES(?,'1') ON CONFLICT(key)
                    DO UPDATE SET value=CAST(CAST(value AS INTEGER)+1 AS TEXT)",
            [mem0ri4n::storage::REPO_GENERATION_KEY],
        )?;
    }
    tx.commit()?;
    Ok(())
}

#[test]
fn replacement_is_atomic_scoped_and_applied_once() -> Result<()> {
    let profile = crate::Profile::parse("docs,red,blue,agent", "git,b,c", None)?;
    let root = std::env::temp_dir().join(format!("folder-check-{}", crate::secret()?));
    std::fs::create_dir(&root)?;
    let path = root.join("mem0ri4n.db");
    let old = "folder-aaaaaaaaaaaaaaaaaaaa";
    let new = "folder-bbbbbbbbbbbbbbbbbbbb";
    let change = "00000000-0000-0000-0000-000000000001:bbbbbbbbbbbbbbbbbbbb";
    drop(mem0ri4n::storage::Store::open(path.to_str().unwrap())?);
    let db = rusqlite::Connection::open(&path)?;
    for (scope, repo) in [
        ("docs", old),
        ("docs", new),
        ("docs", "git"),
        ("red", "b"),
        ("blue", "c"),
    ] {
        db.execute("INSERT INTO repo_sections(scope,repo,path,section_key,heading_path,kind,start_line,end_line,content,content_hash,embedding,model,indexed_at)
                    VALUES(?,?,'a.md','one','Test','section',1,1,'needle','hash',zeroblob(3072),'test','now')",(scope,repo))?;
        db.execute(
            "INSERT INTO repo_files(scope,repo,path) VALUES(?,?,'a.md')",
            (scope, repo),
        )?;
        db.execute(
            "INSERT INTO folder_graphs VALUES(?,?,'demo','{}')",
            (scope, repo),
        )?;
        db.execute(
            "INSERT INTO meta(key,value) VALUES(?,'demo')",
            [format!("repo_index:{scope}:{repo}:commit")],
        )?;
    }
    let count = |table: &str| {
        db.query_row(&format!("SELECT count(*) FROM {table}"), [], |row| {
            row.get::<_, usize>(0)
        })
    };
    assert!(apply_changes(&root, &profile, &format!("{change},bad,"), "").is_err());
    assert_eq!(count("repo_sections")?, 5);
    let tokens = format!("{change},{change},");
    apply_changes(&root, &profile, &tokens, "")?;
    for table in ["repo_sections", "repo_files", "folder_graphs"] {
        assert_eq!(count(table)?, 3);
    }
    assert_eq!(
        db.query_row(
            "SELECT count(*) FROM meta WHERE key LIKE 'repo_index:%:commit'",
            [],
            |r| r.get::<_, usize>(0)
        )?,
        3
    );
    assert_eq!(
        db.query_row(
            "SELECT count(*) FROM repo_sections_fts WHERE repo_sections_fts MATCH 'needle'",
            [],
            |r| r.get::<_, usize>(0)
        )?,
        3
    );
    db.execute(
        "INSERT INTO repo_files(scope,repo,path) VALUES('red','b','new.md')",
        [],
    )?;
    db.execute("DROP TABLE folder_graphs", [])?;
    apply_changes(&root, &profile, &tokens, "")?;
    assert_eq!(count("folder_graphs")?, 0);
    assert_eq!(count("repo_files")?, 4);
    // Remove "red". Its memory and the other folders stay, and a new folder
    // with the same ID keeps its index on the next start.
    db.execute(
        "INSERT INTO memories(id,content,category,created_at,updated_at,scope)
         VALUES('m','kept','insights','a','a','red')",
        [],
    )?;
    let left = crate::Profile::parse("docs,blue,agent", "git,c", None)?;
    let removal = "red:00000000-0000-0000-0000-000000000002";
    for bad in ["agent:", "docs:", "import-x:", "red:short"] {
        let bad = bad.replace(':', removal.strip_prefix("red").filter(|_| !bad.contains("short")).unwrap_or(":"));
        assert!(apply_changes(&root, &left, "", &bad).is_err(), "{bad}");
    }
    apply_changes(&root, &left, "", removal)?;
    let scopes = |table: &str| -> rusqlite::Result<Vec<String>> {
        db.prepare(&format!("SELECT scope FROM {table} ORDER BY scope"))?
            .query_map([], |r| r.get(0))?
            .collect()
    };
    assert_eq!(scopes("repo_files")?, ["blue", "docs", "docs"]);
    assert_eq!(scopes("memories")?, ["red"]);
    db.execute(
        "INSERT INTO repo_files(scope,repo,path) VALUES('red','red','again.md')",
        [],
    )?;
    apply_changes(&root, &left, ",", removal)?;
    assert_eq!(count("repo_files")?, 4);
    drop(db);
    std::fs::remove_file(path)?;
    std::fs::remove_dir(root)?;
    Ok(())
}

pub fn destination(profile: &crate::Profile, scope: &str, tree: &str) -> Result<(usize, String)> {
    ensure!(valid_tree(tree), "Invalid folder ID");
    let Some(index) = profile.folders.iter().position(|f| f.scope == scope) else {
        bail!("Unknown folder scope");
    };
    // Preserve the deployed URI-derived primary ID and named secondary repositories.
    let repo = if index == 0 {
        format!("folder-{tree}")
    } else {
        profile.folders[index].repo.clone()
    };
    Ok((index, repo))
}

#[test]
fn routes_only_folder_scopes() {
    let profile = crate::Profile::parse("docs,red,blue,agent", "a,b,c", None).unwrap();
    let tree = "0123456789abcdef0123";
    for (scope, index, repo) in [
        ("docs", 0, "folder-0123456789abcdef0123"),
        ("red", 1, "b"),
        ("blue", 2, "c"),
    ] {
        assert_eq!(
            destination(&profile, scope, tree).unwrap(),
            (index, repo.into())
        );
    }
    for scope in ["unknown", "agent", "import-files"] {
        assert!(destination(&profile, scope, tree).is_err());
    }
    assert!(destination(&profile, "red", "../x").is_err());
}

fn job(
    client: &UnixStream,
    profile: &crate::Profile,
    writers: &[String],
    port: u16,
    token: &str,
) -> Result<()> {
    client.set_read_timeout(Some(Duration::from_secs(3)))?;
    client.set_write_timeout(Some(Duration::from_secs(2)))?;
    let mut line = String::new();
    BufReader::new(client).take(256).read_line(&mut line)?;
    let fields = line.split_ascii_whitespace().collect::<Vec<_>>();
    let [op, scope, tree] = fields.as_slice() else {
        bail!("Invalid index request")
    };
    let (op, scope, tree) = (*op, *scope, *tree);
    ensure!(matches!(op, "index" | "check"), "Invalid index request");
    let (index, repo) = destination(profile, scope, tree)?;
    let writer = &writers[index];
    let emit = |s: String| {
        let _ = writeln!(&mut &*client, "{}", s.replace(['\n', '\r'], " "));
    };
    let docs = documents(scope, tree, &emit)?;
    crate::index::run(scope, &repo, docs, writer, port, token, op == "index", emit)
}

pub fn listen(
    files: &Path,
    profile: crate::Profile,
    writers: Vec<String>,
    port: u16,
    token: String,
) -> std::io::Result<()> {
    let path = files.join("index.sock");
    if path.exists() {
        std::fs::remove_file(&path)?;
    }
    let listener = UnixListener::bind(path)?;
    thread::spawn(move || {
        for connection in listener.incoming() {
            let Ok(mut client) = connection else { break };
            if let Err(e) = job(&client, &profile, &writers, port, &token) {
                let _ = writeln!(client, "Index stopped · {e}");
            }
            let _ = writeln!(client, "END");
        }
    });
    Ok(())
}
