// Bind the shared folder indexer to this service's two local workers.
use anyhow::{Result, ensure};
use mem0ri4n::{
    embedding::{Embedder, OpenAiCompatProvider},
    repo_index::index_documents,
    repo_remote::RemoteStore,
};

const MODEL: &str = "nomic-embed-text";
const PREFIX: &str = "search_document: ";

pub fn run(
    scope: &str,
    repo: &str,
    docs: Vec<(String, String)>,
    writer: &str,
    port: u16,
    token: &str,
    write: bool,
    emit: impl Fn(String),
) -> Result<()> {
    let count = docs.len();
    ensure!(count > 0, "No Markdown files found. Existing index kept.");
    emit(format!("Checking {count} Markdown files"));
    let graph = if write {
        mem0ri4n::ontology::Graph::from_documents(&docs)?
    } else {
        mem0ri4n::ontology::Graph::default()
    };
    let (terms, confirmed, excluded, errors) = graph.counts();
    let report = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?
        .block_on(async {
            let store = RemoteStore::new("http://127.0.0.1:17301", writer, scope, repo)?.with_folder_graph(graph);
            let provider = OpenAiCompatProvider::new(
                format!("http://127.0.0.1:{port}/v1"),
                MODEL.into(),
                Some(token.into()),
            )
            .with_prefixes(PREFIX.into(), "search_query: ".into());
            let embedder = Embedder::new(Box::new(provider));
            index_documents(
                &store,
                write.then_some(&embedder),
                MODEL,
                PREFIX,
                docs,
                |done, total| emit(format!("Indexed {done} of {total} files")),
            )
            .await
        });
    let r = report.map_err(|e| {
        // Keep server response bodies and paths out of the activity.
        let reason = e.to_string();
        let kind = if reason.contains("lease") || reason.contains("already in use") {
            "Index busy. Retry later."
        } else if reason.contains("embed") {
            "Embedding failed. Check service status."
        } else if reason.contains("path") {
            "Invalid or duplicate document path."
        } else {
            "Local index request failed. Check the service."
        };
        anyhow::anyhow!("{kind}")
    })?;
    let status = match r.mode.as_str() {
        "current" => format!("Up to date · {count} files"),
        "stale" => format!("Update available · {count} files"),
        _ => format!(
            "Up to date · {count} files · {} new vectors · {} reused · {} files removed",
            r.embedded, r.kept, r.files_deleted
        ),
    };
    if terms + errors > 0 {
        emit(format!("{status} · SKOS: {terms} terms, {confirmed} confirmed, {excluded} excluded, {errors} errors"));
    } else {
        emit(status);
    }
    Ok(())
}
