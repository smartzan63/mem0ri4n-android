//! One-shot, offline import. Never accept scope names or SQL from an archive.
use anyhow::{Result, ensure};
use rusqlite::{Connection, params};
use serde_json::Value;
use std::{io::Read, path::Path};

pub fn run(root: &Path, assistant: &str) -> Result<usize> {
    let mut bytes = Vec::new();
    std::io::stdin()
        .take(16 * 1024 * 1024 + 1)
        .read_to_end(&mut bytes)?;
    ensure!(bytes.len() <= 16 * 1024 * 1024);
    let path = root.join("mem0ri4n.db");
    ensure!(path.is_file());
    import(
        &mut Connection::open_with_flags(path, rusqlite::OpenFlags::SQLITE_OPEN_READ_WRITE)?,
        &serde_json::from_slice(&bytes)?,
        assistant,
    )
}

fn import(db: &mut Connection, data: &Value, assistant: &str) -> Result<usize> {
    ensure!(data["format"] == format!("{assistant}-v1") && data["model"] == "embeddinggemma-2-q4");
    let rows = data["rows"]
        .as_array()
        .ok_or_else(|| anyhow::anyhow!("rows"))?;
    ensure!(!rows.is_empty());
    let tx = db.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
    ensure!(!tx.query_row(
        "SELECT EXISTS(SELECT 1 FROM memories WHERE scope=?)",
        [assistant],
        |r| r.get::<_, bool>(0)
    )?);
    let mut ids = std::collections::HashSet::new();
    for row in rows {
        let s = |i: usize| {
            row[i]
                .as_str()
                .ok_or_else(|| anyhow::anyhow!("missing field"))
        };
        ensure!(ids.insert(s(0)?) && !s(1)?.is_empty());
        ensure!(
            serde_json::from_str::<Value>(s(3)?)?.is_array()
                && serde_json::from_str::<Value>(s(4)?)?.is_object()
        );
        let vector = s(5)?;
        ensure!(vector.len() == 6144 && vector.is_ascii());
        let blob = (0..6144)
            .step_by(2)
            .map(|i| u8::from_str_radix(&vector[i..i + 2], 16))
            .collect::<Result<Vec<_>, _>>()?;
        ensure!(matches!(row[8].as_i64(), Some(0 | 1)) && row[10].is_i64());
        tx.execute("INSERT INTO memories(id,content,category,tags,metadata,embedding,created_at,updated_at,archived,last_accessed,access_count,scope) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
            params![s(0)?,s(1)?,s(2)?,s(3)?,s(4)?,blob,s(6)?,s(7)?,row[8].as_i64(),row[9].as_str(),row[10].as_i64(),assistant])?;
    }
    for link in data["links"]
        .as_array()
        .ok_or_else(|| anyhow::anyhow!("links"))?
    {
        let s = |i: usize| {
            link[i]
                .as_str()
                .ok_or_else(|| anyhow::anyhow!("missing field"))
        };
        ensure!(ids.contains(s(0)?) && ids.contains(s(1)?));
        tx.execute("INSERT INTO memory_links(a_id,b_id,similarity,model,status,created_at) VALUES(?,?,?,?,?,?)",
           params![s(0)?,s(1)?,link[2].as_f64(),s(3)?,s(4)?,s(5)?])?;
    }
    tx.commit()?;
    Ok(rows.len())
}

#[test]
fn rejects_cross_scope_and_replay() {
    let path = std::env::temp_dir().join(format!(
        "restore-{}-{}.db",
        std::process::id(),
        super::secret().unwrap()
    ));
    drop(mem0ri4n::storage::Store::open(path.to_str().unwrap()).unwrap());
    let mut db = Connection::open(path).unwrap();
    let mut v = serde_json::json!({"format":"agent-v1","model":"embeddinggemma-2-q4","rows":[["a","hello","fact","[]","{}","00".repeat(3072),"created","updated",0,null,0]],"links":[["a","foreign",0.5,"test","open","today"]]});
    assert!(import(&mut db, &v, "agent").is_err());
    v["links"] = serde_json::json!([]);
    assert!(import(&mut db, &v, "other").is_err());
    assert_eq!(import(&mut db, &v, "agent").unwrap(), 1);
    assert_eq!(
        db.query_row("SELECT scope FROM memories WHERE id='a'", [], |r| r
            .get::<_, String>(0))
            .unwrap(),
        "agent"
    );
    assert!(import(&mut db, &v, "agent").is_err());
    assert_eq!(
        db.query_row(
            "SELECT count(*) FROM memories_fts WHERE memories_fts MATCH 'hello'",
            [],
            |r| r.get::<_, i64>(0)
        )
        .unwrap(),
        1
    );
}
