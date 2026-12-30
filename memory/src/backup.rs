//! Copies of the whole database. A backup is checked before it leaves the app,
//! and a restored file is checked before it replaces anything.
use crate::MODEL;
use anyhow::{Context, Result, bail, ensure};
use mem0ri4n::storage::{SCHEMA_VERSION, Store};
use rusqlite::{Connection, OpenFlags, OptionalExtension};
use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::time::Duration;

const DB: &str = "mem0ri4n.db";
const STAGED: &str = "restore.part";
const PREVIOUS: &str = "mem0ri4n.db.before-restore";
const MARKER: &str = "embedding-model";
const MARKER_BEFORE: &str = "embedding-model.before-restore";
const FOLDERS_KEY: &str = "android_folders";
const MODEL_KEY: &str = "android_embedding_model";
const LIMIT: u64 = 8 * 1024 * 1024 * 1024;

pub fn open(path: &Path) -> Result<Connection> {
    ensure!(path.is_file(), "No database yet. Start mem0ri4n once.");
    let db = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_WRITE)?;
    db.busy_timeout(Duration::from_secs(10))?;
    Ok(db)
}

fn beside(path: &Path, suffix: &str) -> PathBuf {
    let mut name = path.as_os_str().to_owned();
    name.push(suffix);
    name.into()
}

fn remove(path: &Path) -> io::Result<()> {
    match fs::remove_file(path) {
        Err(e) if e.kind() != io::ErrorKind::NotFound => Err(e),
        _ => Ok(()),
    }
}

fn remove_db(path: &Path) -> io::Result<()> {
    ["-wal", "-shm", "-journal", ""]
        .iter()
        .try_for_each(|s| remove(&beside(path, s)))
}

fn intact(db: &Connection) -> Result<()> {
    let result: String = db.query_row("PRAGMA integrity_check", [], |r| r.get(0))?;
    ensure!(result == "ok", "The database is damaged");
    Ok(())
}

fn get(db: &Connection, key: &str) -> Result<Option<String>> {
    Ok(db
        .query_row("SELECT value FROM meta WHERE key=?", [key], |r| r.get(0))
        .optional()?)
}

/// Copy the database while the service may be writing to it. The folder list
/// goes with it, because the scopes mean nothing on a new device without it.
pub fn backup(files: &Path, folders: &str, out: &mut impl Write) -> Result<String> {
    let part = files.join("backup.part");
    remove_db(&part)?;
    let result = (|| {
        let source = open(&files.join(DB))?;
        let mut copy = Connection::open(&part)?;
        // Pages, not rows: the text index refers to row IDs that VACUUM may change.
        rusqlite::backup::Backup::new(&source, &mut copy)?.run_to_completion(
            i32::MAX,
            Duration::from_millis(100),
            None,
        )?;
        copy.query_row("PRAGMA journal_mode=DELETE", [], |_| Ok(()))?;
        intact(&copy)?;
        let model = fs::read_to_string(files.join(MARKER)).unwrap_or_default();
        for (key, value) in [(FOLDERS_KEY, folders), (MODEL_KEY, &model)] {
            copy.execute(
                "INSERT OR REPLACE INTO meta(key,value) VALUES(?,?)",
                (key, value),
            )?;
        }
        let count: i64 = copy.query_row("SELECT count(*) FROM memories", [], |r| r.get(0))?;
        copy.close().map_err(|(_, e)| e)?;
        io::copy(&mut File::open(&part)?, out)?;
        out.flush()?;
        Ok(format!("Backup checked and saved. {count} memories"))
    })();
    remove_db(&part)?;
    result
}

/// Copy the chosen file into the app and check it. Nothing is replaced yet.
/// Returns the folder list of the backup, if it has one, and a summary.
pub fn stage(files: &Path, input: impl Read) -> Result<(String, String)> {
    let path = files.join(STAGED);
    remove_db(&path)?;
    let result = (|| {
        let mut file = File::create(&path)?;
        let size = io::copy(&mut input.take(LIMIT), &mut file)?;
        ensure!(size < LIMIT, "The file is too large");
        file.sync_all()?;
        let mut head = [0; 16];
        ensure!(
            File::open(&path)?.read_exact(&mut head).is_ok() && &head == b"SQLite format 3\0",
            "This is not a mem0ri4n backup"
        );
        inspect(&path)
    })();
    if result.is_err() {
        remove_db(&path)?;
    }
    result
}

fn inspect(path: &Path) -> Result<(String, String)> {
    let db = open(path)?;
    db.execute_batch("PRAGMA trusted_schema=OFF; PRAGMA cell_size_check=ON;")?;
    intact(&db).context("The backup is damaged")?;
    let version: i64 = db.query_row("PRAGMA user_version", [], |r| r.get(0))?;
    ensure!(
        version <= SCHEMA_VERSION,
        "This backup was made by a newer version. Update the app first."
    );
    let objects = |db: &Connection| -> Result<std::collections::HashSet<(String, String)>> {
        let mut query =
            db.prepare("SELECT type,name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'")?;
        Ok(query
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<rusqlite::Result<_>>()?)
    };
    let found = objects(&db)?;
    let has = |name: &str| found.contains(&("table".into(), name.into()));
    ensure!(
        version > 0 && has("memories") && has("meta"),
        "This is not a mem0ri4n backup"
    );
    drop(db);
    let name = path.to_str().context("Invalid database path")?;
    // Migrate the copy now, while a failure still costs nothing.
    drop(Store::open(name).context("The backup cannot be opened")?);
    let db = open(path)?;
    // Triggers and views run on their own. Accept only those the server creates.
    let fresh = beside(path, "-schema");
    remove_db(&fresh)?;
    drop(Store::open(
        fresh.to_str().context("Invalid database path")?,
    )?);
    let known = objects(&Connection::open(&fresh)?)?;
    remove_db(&fresh)?;
    ensure!(
        objects(&db)?
            .iter()
            .all(|o| !matches!(o.0.as_str(), "trigger" | "view") || known.contains(o)),
        "The backup contains unknown database code"
    );
    for table in ["memories", "repo_sections"] {
        ensure!(
            !db.query_row(
                &format!("SELECT EXISTS(SELECT 1 FROM {table} WHERE length(embedding)<>?)"),
                [4 * mem0ri4n::embedding::EMBEDDING_DIM],
                |r| r.get::<_, bool>(0),
            )?,
            "The backup has another vector size"
        );
    }
    db.query_row("PRAGMA journal_mode=DELETE", [], |_| Ok(()))?;
    intact(&db).context("The backup is damaged")?;
    let count = |sql: &str| db.query_row(sql, [], |r| r.get::<_, i64>(0));
    let mut summary = format!(
        "{} memories, {} index sections.",
        count("SELECT count(*) FROM memories")?,
        count("SELECT count(*) FROM repo_sections")?
    );
    if get(&db, MODEL_KEY)?.as_deref() != Some(MODEL) {
        summary +=
            " Made with another embedding model. The next start computes the memory vectors again.";
    }
    Ok((get(&db, FOLDERS_KEY)?.unwrap_or_default(), summary))
}

/// Close the current database into one file. Fails while anything uses it.
fn settle(path: &Path) -> Result<()> {
    if !path.exists() {
        return Ok(());
    }
    let db = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_WRITE)?;
    db.busy_timeout(Duration::from_secs(2))?;
    let result = db
        .query_row("PRAGMA journal_mode=DELETE", [], |_| Ok(()))
        .and_then(|()| db.execute_batch("BEGIN EXCLUSIVE; COMMIT;"));
    match result.as_ref().map_err(rusqlite::Error::sqlite_error_code) {
        Err(Some(rusqlite::ErrorCode::DatabaseBusy | rusqlite::ErrorCode::DatabaseLocked)) => {
            bail!("The database is in use. Stop the service first.")
        }
        // A damaged database is a good reason to restore. Keep its bytes below.
        _ => Ok(()),
    }
}

fn copy(from: &Path, to: &Path) -> Result<()> {
    let part = beside(to, ".part");
    fs::copy(from, &part)?;
    File::open(&part)?.sync_all()?;
    Ok(fs::rename(part, to)?)
}

/// Replace the database with the checked copy. The old one stays beside it
/// until a start succeeds. Every step before the last rename leaves it in use.
pub fn restore(files: &Path) -> Result<()> {
    let (staged, current) = (files.join(STAGED), files.join(DB));
    let (previous, marker) = (files.join(PREVIOUS), files.join(MARKER));
    ensure!(staged.is_file(), "Choose the backup again");
    let same = get(&open(&staged)?, MODEL_KEY)?.as_deref() == Some(MODEL);
    settle(&current)?;
    // Two restores without a start in between keep the oldest copy.
    if current.exists() && !previous.exists() {
        remove(&files.join(MARKER_BEFORE))?;
        if marker.exists() {
            copy(&marker, &files.join(MARKER_BEFORE))?;
        }
        let wal = beside(&current, "-wal");
        if wal.exists() {
            copy(&wal, &beside(&previous, "-wal"))?;
        }
        copy(&current, &previous)?;
    }
    // Without the marker the next start computes the memory vectors again.
    remove(&marker)?;
    for suffix in ["-wal", "-shm", "-journal"] {
        remove(&beside(&current, suffix))?;
    }
    fs::rename(&staged, &current)?;
    if same {
        fs::write(marker, MODEL)?;
    }
    Ok(())
}

pub fn undo(files: &Path) -> Result<()> {
    let (current, previous) = (files.join(DB), files.join(PREVIOUS));
    ensure!(previous.is_file(), "No earlier database");
    settle(&current)?;
    for suffix in ["-wal", "-shm", "-journal"] {
        remove(&beside(&current, suffix))?;
    }
    remove(&files.join(MARKER))?;
    let wal = beside(&previous, "-wal");
    if wal.exists() {
        fs::rename(wal, beside(&current, "-wal"))?;
    }
    fs::rename(previous, current)?;
    let before = files.join(MARKER_BEFORE);
    if before.exists() {
        fs::rename(before, files.join(MARKER))?;
    }
    Ok(())
}

/// The restored database works, so the earlier copy is no longer needed.
pub fn confirm(files: &Path) -> io::Result<()> {
    remove_db(&files.join(PREVIOUS))?;
    remove(&files.join(MARKER_BEFORE))
}

/// Saved memories in one scope, for the question before a folder is removed.
pub fn memories(files: &Path, scope: &str) -> Result<i64> {
    let path = files.join(DB);
    if !path.exists() {
        return Ok(0);
    }
    Ok(open(&path)?.query_row(
        "SELECT count(*) FROM memories WHERE scope=?",
        [scope],
        |r| r.get(0),
    )?)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn add(db: &Connection, id: &str) {
        db.execute(
            "INSERT INTO memories(id,content,category,embedding,created_at,updated_at,scope)
             VALUES(?1,'note '||?1,'insights',zeroblob(3072),'a','a','notes')",
            [id],
        )
        .unwrap();
    }
    fn ids(path: &Path) -> Vec<String> {
        let db = open(path).unwrap();
        let mut query = db
            .prepare(
                "SELECT m.id FROM memories_fts f JOIN memories m ON m.rowid=f.rowid
                      WHERE memories_fts MATCH 'note' ORDER BY m.id",
            )
            .unwrap();
        query
            .query_map([], |r| r.get(0))
            .unwrap()
            .collect::<rusqlite::Result<_>>()
            .unwrap()
    }

    #[test]
    fn backup_reads_the_wal_and_a_failed_restore_keeps_the_old_database() -> Result<()> {
        let root = std::env::temp_dir().join(format!("backup-{}", crate::secret()?));
        fs::create_dir(&root)?;
        let path = root.join(DB);
        assert!(backup(&root, "", &mut Vec::new()).is_err());
        drop(Store::open(path.to_str().unwrap())?);
        fs::write(root.join(MARKER), MODEL)?;
        let live = open(&path)?;
        live.query_row("PRAGMA journal_mode=WAL", [], |_| Ok(()))?;
        live.execute_batch("PRAGMA wal_autocheckpoint=0")?;
        for id in ["a", "b", "c"] {
            add(&live, id);
        }
        live.execute("DELETE FROM memories WHERE id='a'", [])?;
        assert!(fs::metadata(beside(&path, "-wal"))?.len() > 0);
        // The main file alone does not have these rows yet.
        let alone = root.join("alone.db");
        fs::copy(&path, &alone)?;
        assert!(ids(&alone).is_empty());
        let mut file = Vec::new();
        backup(&root, "[1]", &mut file)?;
        assert!(!root.join("backup.part").exists());
        assert_eq!(memories(&root, "notes")?, 2);
        add(&live, "later");

        // A running service blocks the exchange, not the check.
        let (folders, summary) = stage(&root, &file[..])?;
        assert_eq!(folders, "[1]");
        assert!(summary.starts_with("2 memories") && !summary.contains("another"));
        assert!(restore(&root).unwrap_err().to_string().contains("in use"));
        assert_eq!(ids(&path), ["b", "c", "later"]);
        drop(live);

        // Bad files never reach the database.
        let foreign = root.join("foreign.db");
        let changed = |sql: &str| -> Result<Vec<u8>> {
            fs::write(&foreign, &file)?;
            Connection::open(&foreign)?.execute_batch(sql)?;
            Ok(fs::read(&foreign)?)
        };
        let mut damaged = file.clone();
        let from = damaged.len() / 3;
        damaged[from..].fill(0x5a);
        for (bad, reason) in [
            (b"not a database".to_vec(), "not a mem0ri4n backup"),
            (file[..file.len() / 2].to_vec(), "damaged"),
            (damaged, "damaged"),
            (changed("PRAGMA user_version=99")?, "newer version"),
            (changed("DROP TABLE memories")?, "not a mem0ri4n backup"),
            (
                changed(
                    "CREATE TRIGGER extra AFTER INSERT ON meta BEGIN DELETE FROM memories; END",
                )?,
                "unknown database code",
            ),
            (
                changed("UPDATE memories SET embedding=zeroblob(8)")?,
                "vector size",
            ),
        ] {
            let error = stage(&root, &bad[..]).unwrap_err();
            assert!(
                format!("{error:#}").contains(reason),
                "{error:#} for {reason}"
            );
            assert!(!root.join(STAGED).exists());
            assert!(restore(&root).is_err());
            assert_eq!(ids(&path), ["b", "c", "later"]);
        }
        // The second copy cannot be written: the old database stays in use.
        stage(&root, &file[..])?;
        fs::create_dir(root.join("mem0ri4n.db.before-restore.part"))?;
        assert!(restore(&root).is_err());
        assert_eq!(ids(&path), ["b", "c", "later"]);
        assert_eq!(fs::read_to_string(root.join(MARKER))?, MODEL);
        fs::remove_dir(root.join("mem0ri4n.db.before-restore.part"))?;

        restore(&root)?;
        assert_eq!(ids(&path), ["b", "c"]);
        assert_eq!(ids(&root.join(PREVIOUS)), ["b", "c", "later"]);
        undo(&root)?;
        assert_eq!(ids(&path), ["b", "c", "later"]);
        assert_eq!(fs::read_to_string(root.join(MARKER))?, MODEL);
        assert!(undo(&root).is_err());

        // A backup from another model has to go through reembed.
        let other = changed("UPDATE meta SET value='older' WHERE key='android_embedding_model'")?;
        assert!(
            stage(&root, &other[..])?
                .1
                .contains("another embedding model")
        );
        restore(&root)?;
        assert!(!root.join(MARKER).exists());
        // A damaged current database can still be replaced, and it is kept.
        fs::write(&path, b"broken")?;
        stage(&root, &file[..])?;
        restore(&root)?;
        assert_eq!(ids(&path), ["b", "c"]);
        assert_eq!(fs::read_to_string(root.join(MARKER))?, MODEL);
        assert_eq!(ids(&root.join(PREVIOUS)), ["b", "c", "later"]);
        confirm(&root)?;
        let mut left: Vec<_> = fs::read_dir(&root)?
            .map(|e| e.unwrap().file_name().into_string().unwrap())
            .collect();
        left.sort();
        assert_eq!(left, ["alone.db", "embedding-model", "foreign.db", DB]);
        for name in left {
            fs::remove_file(root.join(name))?;
        }
        Ok(fs::remove_dir(root)?)
    }
}
