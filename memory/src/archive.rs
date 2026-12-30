//! One folder's index as a file: JSON lines, closed by a digest of everything
//! before it. Export and import share one check, so an exported file is always
//! accepted. Memories, keys, scope names and absolute paths never enter it.
use crate::{MODEL, PREFIX};
use anyhow::{Context, Result, bail, ensure};
use mem0ri4n::storage::{FileMeta, REPO_GENERATION_KEY, now_ms};
use rusqlite::{Connection, OptionalExtension, params};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::collections::HashSet;
use std::io::{BufRead, Read, Write};

const FORMAT: &str = "mem0ri4n-index";
const DIMENSIONS: usize = mem0ri4n::embedding::EMBEDDING_DIM;
const FILES: usize = 20_000;
const SECTIONS: usize = 200_000;
const TEXT: usize = 64 * 1024;
const TOTAL: usize = 256 * 1024 * 1024;
const LINE: u64 = 16 * 1024 * 1024;

fn meta(scope: &str, repo: &str, name: &str) -> String {
    format!("repo_index:{scope}:{repo}:{name}")
}

fn digest(value: &str) -> bool {
    value.len() == 64 && value.bytes().all(|b| b.is_ascii_hexdigit())
}

fn text<'a>(row: &'a Value, name: &str) -> Result<&'a str> {
    row[name].as_str().context("Missing field in index file")
}

/// The same rule as the folder indexer, for a file that may come from anyone.
fn path(value: &str) -> Result<()> {
    ensure!(
        value.ends_with(".md")
            && value.len() <= 4096
            && !value.contains(['\0', '\\'])
            && !value.split('/').any(|p| matches!(p, "" | "." | "..")),
        "Invalid path in index file"
    );
    Ok(())
}

fn graph_paths(value: &Value) -> Result<()> {
    match value {
        Value::Array(items) => items.iter().try_for_each(graph_paths),
        Value::Object(items) => {
            items
                .iter()
                .try_for_each(|(name, item)| match (name.as_str(), item.as_str()) {
                    ("path", Some(p)) => path(p),
                    _ => graph_paths(item),
                })
        }
        _ => Ok(()),
    }
}

#[derive(Default)]
struct Check {
    files: HashSet<String>,
    sections: usize,
    bytes: usize,
    graph: bool,
}

impl Check {
    fn file(&mut self, row: &Value) -> Result<FileMeta> {
        let name = text(row, "path")?;
        path(name)?;
        ensure!(
            self.files.insert(name.into()),
            "Repeated file in index file"
        );
        ensure!(self.files.len() <= FILES, "Too many files in index file");
        Ok(serde_json::from_value::<FileMeta>(row["meta"].clone())?.normalized())
    }

    /// Check one section and return its vector as stored.
    fn section(&mut self, row: &Value) -> Result<Vec<u8>> {
        ensure!(
            self.files.contains(text(row, "path")?),
            "Section without a file in index file"
        );
        self.sections += 1;
        for name in ["key", "heading", "content"] {
            let size = text(row, name)?.len();
            ensure!(size <= TEXT, "Section too large for an index file");
            self.bytes += size;
        }
        ensure!(
            self.sections <= SECTIONS && self.bytes <= TOTAL,
            "Index file exceeds its limits"
        );
        let line = |name: &str| row[name].as_u64().filter(|n| *n <= u64::from(u32::MAX));
        ensure!(
            matches!(text(row, "kind")?, "section" | "file")
                && line("start").zip(line("end")).is_some_and(|(a, b)| a <= b)
                && digest(text(row, "hash")?),
            "Invalid section in index file"
        );
        let hex = text(row, "vector")?;
        ensure!(
            hex.len() == DIMENSIONS * 8 && hex.bytes().all(|b| b.is_ascii_hexdigit()),
            "Wrong vector size in index file"
        );
        let blob = (0..hex.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&hex[i..i + 2], 16))
            .collect::<Result<Vec<_>, _>>()?;
        // The embedder stores unit vectors. This also rejects NaN and infinity.
        let norm: f32 = blob
            .chunks_exact(4)
            .map(|b| f32::from_le_bytes([b[0], b[1], b[2], b[3]]).powi(2))
            .sum();
        ensure!(
            (0.98..1.02).contains(&norm),
            "Invalid vector values in index file"
        );
        Ok(blob)
    }

    fn graph(&mut self, value: &Value) -> Result<()> {
        ensure!(!self.graph, "Repeated graph in index file");
        self.graph = true;
        serde_json::from_value::<mem0ri4n::ontology::Graph>(value.clone())?;
        graph_paths(value)
    }
}

pub fn export(db: &mut Connection, scope: &str, repo: &str, out: impl Write) -> Result<String> {
    // One read transaction: a running indexer cannot change the set midway.
    let tx = db.transaction()?;
    let get = |name: &str| {
        tx.query_row(
            "SELECT value FROM meta WHERE key=?",
            [meta(scope, repo, name)],
            |r| r.get::<_, String>(0),
        )
        .optional()
    };
    let commit = get("commit")?.filter(|c| digest(c));
    let (Some(commit), Some("[]")) = (commit, get("dirty")?.as_deref()) else {
        bail!("No complete index for this folder. Index it first.");
    };
    ensure!(
        !tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM repo_sections WHERE scope=? AND repo=? AND model<>?)",
            (scope, repo, MODEL),
            |r| r.get::<_, bool>(0),
        )?,
        "This index uses another embedding model. Index the folder first."
    );
    let mut out = std::io::BufWriter::new(out);
    let mut sha = Sha256::new();
    let mut emit = |value: Value| -> Result<()> {
        let line = format!("{value}\n");
        ensure!(
            line.len() as u64 <= LINE,
            "Entry too large for an index file"
        );
        sha.update(&line);
        Ok(out.write_all(line.as_bytes())?)
    };
    emit(
        json!({"format":FORMAT, "version":1, "model":MODEL, "prefix":PREFIX,
                "dimensions":DIMENSIONS, "commit":commit}),
    )?;
    let mut check = Check::default();
    // A file without a repo_files row (an older index) still needs one here.
    let mut files = tx.prepare(
        "SELECT p.path, coalesce(f.description,''), coalesce(f.tags,'[]'), coalesce(f.doc_type,''),
                coalesce(f.updated,''), coalesce(f.status,'')
         FROM (SELECT path FROM repo_files WHERE scope=?1 AND repo=?2
               UNION SELECT path FROM repo_sections WHERE scope=?1 AND repo=?2) p
         LEFT JOIN repo_files f ON f.scope=?1 AND f.repo=?2 AND f.path=p.path ORDER BY p.path",
    )?;
    let mut rows = files.query((scope, repo))?;
    while let Some(r) = rows.next()? {
        let tags: Value = serde_json::from_str(&r.get::<_, String>(2)?)?;
        let row = json!({"path":r.get::<_, String>(0)?, "meta":{"description":r.get::<_, String>(1)?,
            "tags":tags, "type":r.get::<_, String>(3)?, "updated":r.get::<_, String>(4)?,
            "status":r.get::<_, String>(5)?}});
        check.file(&row)?;
        emit(json!({"file":row}))?;
    }
    let mut sections = tx.prepare(
        "SELECT path, section_key, heading_path, kind, start_line, end_line, content, content_hash,
                lower(hex(embedding)) FROM repo_sections WHERE scope=? AND repo=? ORDER BY id",
    )?;
    let mut rows = sections.query((scope, repo))?;
    while let Some(r) = rows.next()? {
        let s = |i: usize| r.get::<_, String>(i);
        let row = json!({"path":s(0)?, "key":s(1)?, "heading":s(2)?, "kind":s(3)?,
            "start":r.get::<_, u32>(4)?, "end":r.get::<_, u32>(5)?, "content":s(6)?,
            "hash":s(7)?, "vector":s(8)?});
        check.section(&row)?;
        emit(json!({"section":row}))?;
    }
    let graph: Option<String> = tx
        .query_row(
            "SELECT graph FROM folder_graphs WHERE scope=? AND repo=? AND snapshot=?",
            (scope, repo, &commit),
            |r| r.get(0),
        )
        .optional()?;
    if let Some(graph) = graph {
        let graph = serde_json::from_str(&graph)?;
        check.graph(&graph)?;
        emit(json!({"graph":graph}))?;
    }
    let end = format!("{:x}", sha.finalize());
    writeln!(out, "{}", json!({"end":end}))?;
    out.flush()?;
    Ok(format!(
        "Exported {} files, {} sections",
        check.files.len(),
        check.sections
    ))
}

/// Replace one folder's index in one transaction. Any error keeps the old one.
pub fn import(
    db: &mut Connection,
    scope: &str,
    repo: &str,
    mut input: impl BufRead,
) -> Result<String> {
    let mut sha = Sha256::new();
    let mut next = || -> Result<(Value, String)> {
        let before = format!("{:x}", sha.clone().finalize());
        let mut line = Vec::new();
        (&mut input).take(LINE).read_until(b'\n', &mut line)?;
        ensure!(line.last() == Some(&b'\n'), "Incomplete index file");
        sha.update(&line);
        let value = serde_json::from_slice(&line)
            .ok()
            .context("This is not a mem0ri4n index file")?;
        Ok((value, before))
    };
    let (header, _) = next()?;
    ensure!(
        header["format"] == FORMAT,
        "This is not a mem0ri4n index file"
    );
    ensure!(
        header["version"] == 1,
        "This index file needs another app version"
    );
    ensure!(
        header["model"] == MODEL && header["prefix"] == PREFIX,
        "This index was made with another embedding model. Index the folder on this device."
    );
    ensure!(
        header["dimensions"] == DIMENSIONS,
        "Wrong vector size in index file"
    );
    let commit = text(&header, "commit")?;
    ensure!(digest(commit), "Invalid header in index file");

    let tx = db.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
    let lease: Option<String> = tx
        .query_row(
            "SELECT value FROM meta WHERE key=?",
            [meta(scope, repo, "lease")],
            |r| r.get(0),
        )
        .optional()?;
    ensure!(
        !lease
            .and_then(|v| serde_json::from_str::<Value>(&v).ok())
            .is_some_and(|v| v["expires_at_ms"].as_u64() > Some(now_ms())),
        "Index busy. Retry later."
    );
    crate::folder::clear(&tx, scope, repo)?;
    let mut check = Check::default();
    let mut tags = std::collections::HashMap::new();
    let mut graph = None;
    loop {
        let (row, before) = next()?;
        if let Some(end) = row["end"].as_str() {
            ensure!(end == before, "Damaged index file");
            break;
        } else if row["file"].is_object() {
            let row = &row["file"];
            let m = check.file(row)?;
            let list = serde_json::to_string(&m.tags)?;
            let name = text(row, "path")?;
            tx.execute(
                "INSERT INTO repo_files(scope,repo,path,description,tags,doc_type,updated,status)
                 VALUES(?,?,?,?,?,?,?,?)",
                params![
                    scope,
                    repo,
                    name,
                    m.description,
                    list,
                    m.doc_type,
                    m.updated,
                    m.status
                ],
            )?;
            if !m.tags.is_empty() {
                tags.insert(name.to_owned(), list);
            }
        } else if row["section"].is_object() {
            let row = &row["section"];
            let vector = check.section(row)?;
            // Without author tags the server derives them later, as after indexing.
            let author = tags.get(text(row, "path")?);
            let derived = if author.is_some() {
                mem0ri4n::storage::TAGS_AUTHOR
            } else {
                mem0ri4n::storage::TAGS_FROM_WORDS
            };
            tx.execute(
                "INSERT INTO repo_sections(scope,repo,path,section_key,heading_path,kind,start_line,end_line,
                    content,content_hash,embedding,model,indexed_at,tags,tags_derived)
                 VALUES(?,?,?,?,?,?,?,?,?,?,?,?,strftime('%Y-%m-%dT%H:%M:%fZ','now'),?,?)",
                params![scope, repo, text(row, "path")?, text(row, "key")?, text(row, "heading")?,
                    text(row, "kind")?, row["start"].as_u64(), row["end"].as_u64(),
                    text(row, "content")?, text(row, "hash")?, vector, MODEL, author, derived],
            )
            .context("Repeated section in index file")?;
        } else if row["graph"].is_object() {
            check.graph(&row["graph"])?;
            graph = Some(row["graph"].to_string());
        } else {
            bail!("Unknown entry in index file");
        }
    }
    ensure!(
        input.read(&mut [0])? == 0,
        "Unexpected data after the end of the index file"
    );
    // Leave the fingerprint out. The next index run then compares every piece
    // with the files on this device instead of trusting the imported marker.
    for (name, value) in [("commit", commit), ("dirty", "[]")] {
        tx.execute(
            "INSERT INTO meta(key,value) VALUES(?,?)",
            (meta(scope, repo, name), value),
        )?;
    }
    if let Some(graph) = graph {
        tx.execute(
            "INSERT INTO folder_graphs(scope,repo,snapshot,graph) VALUES(?,?,?,?)",
            (scope, repo, commit, graph),
        )?;
    }
    tx.execute(
        "INSERT INTO meta(key,value) VALUES(?,'1') ON CONFLICT(key)
         DO UPDATE SET value=CAST(CAST(value AS INTEGER)+1 AS TEXT)",
        [REPO_GENERATION_KEY],
    )?;
    tx.commit()?;
    Ok(format!(
        "Imported {} files, {} sections. Index now compares them with this folder.",
        check.files.len(),
        check.sections
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{Json, Router, routing::post};
    use mem0ri4n::embedding::{Embedder, OpenAiCompatProvider};
    use mem0ri4n::repo_index::{IndexReport, LocalStore, index_documents};
    use mem0ri4n::storage::Store;

    async fn vectors(Json(body): Json<Value>) -> Json<Value> {
        let data: Vec<_> = body["input"]
            .as_array()
            .unwrap()
            .iter()
            .enumerate()
            .map(|(i, text)| {
                let mut v = vec![0f32; DIMENSIONS];
                let hash = Sha256::digest(text.as_str().unwrap());
                v[usize::from(hash[0])] = 0.6;
                v[256 + usize::from(hash[1])] = 0.8;
                json!({"index":i, "embedding":v})
            })
            .collect();
        Json(json!({"data":data}))
    }

    fn docs() -> Vec<(String, String)> {
        let mut docs: Vec<_> = (0..40)
            .map(|i| {
                let body = format!("Needle{i} grows beside the blue gate. ").repeat(20);
                (
                    format!("notes/day {i}.md"),
                    format!("---\ndescription: Day {i}\ntags: [garden]\n---\n# Day {i}\n{body}\n## Later\n{body}\n"),
                )
            })
            .collect();
        docs.push(("пример.md".into(), "# Пример\nКороткая заметка.\n".into()));
        docs
    }

    #[tokio::test]
    async fn round_trip_reuses_every_section_and_refuses_bad_files() -> Result<()> {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await?;
        let url = format!("http://{}/v1", listener.local_addr()?);
        tokio::spawn(async move {
            axum::serve(
                listener,
                Router::new().route("/v1/embeddings", post(vectors)),
            )
            .await
            .unwrap();
        });
        let embedder = Embedder::new(Box::new(
            OpenAiCompatProvider::new(url, MODEL.into(), None)
                .with_prefixes(PREFIX.into(), String::new()),
        ));
        let root = std::env::temp_dir().join(format!("archive-{}", crate::secret()?));
        std::fs::create_dir(&root)?;
        let open = |name: &str| -> Result<(Store, Connection)> {
            let path = root.join(name);
            let store = Store::open(path.to_str().unwrap())?;
            Ok((store, Connection::open(path)?))
        };
        let run = async |store: &Store, scope: &str, repo: &str, docs| -> Result<IndexReport> {
            let local = LocalStore::new(store, scope, repo);
            index_documents(&local, Some(&embedder), MODEL, PREFIX, docs, |_, _| ()).await
        };
        let (one, mut from) = open("one.db")?;
        let (two, mut to) = open("two.db")?;
        assert!(export(&mut from, "red", "red", Vec::new()).is_err());
        let first = run(&one, "red", "red", docs()).await?;
        assert!(first.embedded > 80);
        run(
            &one,
            "secret-scope",
            "other",
            vec![("x.md".into(), "# Private\n".into())],
        )
        .await?;
        from.execute(
            "INSERT INTO memories(id,content,category,created_at,updated_at,scope)
             VALUES('m','private memory','insights','a','a','red')",
            [],
        )?;
        let mut file = Vec::new();
        export(&mut from, "red", "red", &mut file)?;
        let body = String::from_utf8(file.clone())?;
        for hidden in ["secret-scope", "Private", "private memory", "\"red\""] {
            assert!(!body.contains(hidden), "{hidden}");
        }

        // The target folder has an older index. Its neighbour must not change.
        run(&two, "blue", "b", vec![("old.md".into(), "# Old\n".into())]).await?;
        run(
            &two,
            "green",
            "g",
            vec![("keep.md".into(), "# Keep\n".into())],
        )
        .await?;
        let state = |db: &Connection| -> Result<Vec<String>> {
            let mut query = db.prepare(
                "SELECT scope||repo||path||section_key||content_hash FROM repo_sections
                 UNION ALL SELECT key||value FROM meta ORDER BY 1",
            )?;
            Ok(query
                .query_map([], |r| r.get(0))?
                .collect::<rusqlite::Result<_>>()?)
        };
        let before = state(&to)?;
        let lines: Vec<&str> = body.lines().collect();
        // Recompute the digest, so each case reaches its own check.
        let seal = |lines: &[String]| {
            let text: String = lines.iter().map(|l| format!("{l}\n")).collect();
            let end = format!("{:x}", Sha256::digest(&text));
            format!("{text}{}\n", json!({"end":end})).into_bytes()
        };
        let edit = |from: &str, to: &str| {
            let changed: Vec<_> = lines[..lines.len() - 1]
                .iter()
                .map(|l| l.replace(from, to))
                .collect();
            assert!(changed.iter().zip(&lines).any(|(a, b)| a != b), "{from}");
            seal(&changed)
        };
        let nan = "0000c07f".to_owned();
        let vector = lines.iter().find(|l| l.contains("\"vector\"")).unwrap();
        let start = vector.find("\"vector\":\"").unwrap() + 10;
        let hex = &vector[start..start + 32];
        let mut repeated: Vec<String> = lines[..lines.len() - 1]
            .iter()
            .map(|l| (*l).into())
            .collect();
        repeated.push(repeated.last().unwrap().clone());
        let mut flipped = file.clone();
        let middle = flipped.len() / 2;
        flipped[middle] ^= 1;
        for (bad, reason) in [
            (edit(MODEL, "another-model"), "another embedding model"),
            (
                edit("\"version\":1", "\"version\":2"),
                "another app version",
            ),
            (
                edit("\"dimensions\":768", "\"dimensions\":384"),
                "vector size",
            ),
            (edit("notes/day 7.md", "../day 7.md"), "path"),
            (edit("notes/day 7.md", "/data/day 7.md"), "path"),
            (edit(hex, &nan.repeat(4)), "vector values"),
            (edit(hex, &hex[..24]), "vector size"),
            (seal(&repeated), "Repeated section"),
            (file[..file.len() - 90].to_vec(), "Incomplete"),
            (
                b"PK\x03\x04 not an index\n".to_vec(),
                "not a mem0ri4n index",
            ),
            ([file.clone(), b"{}\n".to_vec()].concat(), "Unexpected data"),
            (flipped, ""),
        ] {
            let error = import(&mut to, "blue", "b", &bad[..]).unwrap_err();
            assert!(
                format!("{error:#}").contains(reason),
                "{error:#} for {reason}"
            );
            assert_eq!(state(&to)?, before, "{reason}");
        }

        import(&mut to, "blue", "b", &file[..])?;
        assert!(
            state(&to)?
                .iter()
                .any(|row| row.starts_with("greengkeep.md"))
        );
        assert!(!state(&to)?.iter().any(|row| row.contains("old.md")));
        let hits = two.repo_keyword_search(&["blue".into()], "Needle7", 5)?;
        assert!(!hits.is_empty());
        let mut again = Vec::new();
        export(&mut to, "blue", "b", &mut again)?;
        assert_eq!(again, file);
        let next = run(&two, "blue", "b", docs()).await?;
        assert_eq!((next.embedded, next.files_deleted), (0, 0));
        assert_eq!(next.kept, first.embedded);
        let mut changed = docs();
        changed[3].1 = "# Changed\nNew words.\n".into();
        assert_eq!(run(&two, "blue", "b", changed).await?.embedded, 1);
        drop((one, two, from, to));
        for name in ["one.db", "two.db"] {
            std::fs::remove_file(root.join(name))?;
        }
        Ok(std::fs::remove_dir(root)?)
    }
}
