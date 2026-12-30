# How mem0ri4n runs on Android

The Android app owns the folder permissions and the lifetime of the service. A Rust supervisor starts the memory server and connects it to an embedding provider. The server and folder indexer share that provider, so a search and an index update use the same model.

[Behavior specification](spec.md) · [Design decisions](adr/README.md) · [Build guide](build.md)

## Follow a search

```text
Local or assistant client
    │  MCP over loopback HTTP, client key
    ▼
Memory server ───── SQLite (memories, sections, vectors, links)
    │  query text
    ▼
Embedding gateway ◄──── Folder indexer (document text)
    │
    ├── Standalone ── llama-server ── EmbeddingGemma 2 Q4
    └── Shared ────── relay ───────── trusted provider app
```

Consider a search for a repair note in the primary folder.

1. The client calls the MCP `search` tool with `source` set to `repo`. The server resolves the key and selects the allowed scopes. An assistant client must request the primary scope explicitly because its default scope is the assistant's own.
2. The core asks the embedding provider for a query vector. The supervisor configures `search_query: ` for questions and `search_document: ` for indexed text. The trailing spaces are part of the prefixes.
3. The core combines cosine similarity with full-text ranking over stored sections. A hit includes the repository, path, heading, line range and snippet. Search can return an indexed passage without opening the original file again.
4. The patched core can add one-hop glossary relations from a clean folder snapshot. For a question that mentions a concept, it checks the configured primary scope. Exact concept lookup also works in other requested, authorized scopes.

The [core preparation script](../prepare-core.sh) pins a revision and applies [the Android patch](../folder-index.patch). The search path runs through `repo_search_tool` in `core/src/server.rs`, `repo_search` in `core/src/repo_index.rs` and `lookup` in `core/src/ontology.rs`. Those files appear locally after preparation.

## Process ownership

| Component | Responsibility |
| --- | --- |
| [Main](../java/Main.java) and [Engine](../java/Engine.java) | Show status, manage Android service ownership, prepare the model and start the supervisor. |
| [Rust supervisor](../memory/src/main.rs) | Create scoped credentials, start workers, test access and embeddings, and monitor worker exits. |
| [Memory core](../prepare-core.sh) | Serve authenticated clients, store memories and index data in SQLite, and rank results. |
| [Standalone gateway](../memory/src/idle.rs) or [shared relay](../memory/src/shared.rs) | Forward embedding requests using a credential separate from the MCP client keys. |
| [HomeIndex](../java/HomeIndex.java) and [FolderReader](../java/FolderReader.java) | Queue folder jobs and read Android document trees through the app's grants. |

[build.sh](../build.sh) packages executable workers in the APK's ARM64 library directory. Android extracts them on install. Java starts `libengine.so` with a process builder. Rust starts `libmem0ri4n.so` and, in standalone mode, the model worker. These are child processes, so the app can release the model while keeping the database open.

The supervisor treats the end of its standard input as a stop request. [Worker](../memory/src/nomic.rs) also sets a parent-death signal so that its children exit if the supervisor dies. During a normal run, Android watches the supervisor's output for readiness and wake requests.

## Three ways to run the model

The default build starts the CPU executable. An optional Snapdragon build tries Hexagon first. [Model startup](../memory/src/nomic.rs) checks the layer count and an HTP buffer allocation before reporting NPU use. The standalone gateway keeps its endpoint open when the worker goes idle. A later request reloads the worker.

In shared mode, [SharedNomic](../java/SharedNomic.java) verifies the provider's signing certificate and binds to the configured Android service. It passes a read-only file descriptor for the weights. The provider returns a local endpoint, a temporary key and the model name. The relay forwards the text to embed. The database and folder grants stay with mem0ri4n.

If the initial connection fails, Android starts standalone mode. If an established connection drops, Android signals the supervisor to stop. The service can then recover through the normal startup path. A slow request follows a different path. The relay keeps the original request in flight while Java briefly binds again to wake the provider.

## How a folder becomes searchable

The folder picker grants read access to a document tree. [HomeIndex](../java/HomeIndex.java) sends an operation, a scope and a tree ID to the supervisor over a private Unix socket. The ID is the first 20 hexadecimal digits of the SHA-256 digest of the URI string.

[The Rust reader](../memory/src/folder.rs) asks Java to list directories and read files over a second socket. Java checks the selected tree ID and resolves each path within the grant. If a provider omits a file's length, Java counts a bounded copy in the app cache before sending the content.

[The indexer](../memory/src/index.rs) passes the complete set of documents to the patched core. Its fingerprint includes the paths, text, model and embedding settings. A status check stops after comparing the stored state. An update acquires a write lease, reuses unchanged vectors, embeds changed sections and removes paths missing from the new snapshot. An interrupted update can leave partial work. A dirty marker prevents a later check from treating it as complete.

The optional [Git helper](../index-home.py) reads committed Markdown from the main branch. Its repository ID differs from the primary Android folder ID, even though both use the same write scope.

## What survives a restart

Android preferences hold the folder list with its URIs, switches and automatic indexing choices. Private app files hold client keys, the model copy and the SQLite database. [IndexScopes](../java/IndexScopes.java) passes the list to each worker. [Folder replacement](../memory/src/folder.rs) and removal run before the server admits clients. The one-shot commands for [index files](../memory/src/archive.rs) and [backups](../memory/src/backup.rs) use the same supervisor binary. Their data goes through pipes, so only Java touches the file picker.

Two views use this data differently. The [graph view](../java/GraphPanel.java) loads a packaged page and lets Java authenticate a limited set of read requests for one scope. The [resource panel](../java/ResourcesPanel.java) displays measurements from the [process monitor](../memory/src/resources.rs).
