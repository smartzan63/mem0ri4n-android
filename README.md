# ![mem0ri4n for Android](docs/images/mem0ri4n.svg)

Search your Markdown notes from a coding assistant on the same Android device. The app runs the [mem0ri4n Rust server](https://github.com/smartzan63/mem0ri4n), a SQLite database and the EmbeddingGemma 2 embedding model on your phone. You can also explore the graph inside the app without connecting an assistant.

[Build from source](docs/build.md) · [Try a search](#try-a-search) · [How it works](docs/architecture.md) · [Privacy](docs/privacy.md) · [Contribute](CONTRIBUTING.md)

## Try a search

This is a source release. [Build and sign the APK](docs/build.md) for an ARM64 phone running Android 10 or later. The default CPU build works without a separate model server. The build downloads the weights once. The installed app can index and search offline.

1. Create a folder. Save a file called `repairs.md` with the sentence “The spare valve is in the blue drawer.”
2. Open mem0ri4n. Under Settings, tap Run self-check and wait for it to finish. Under Memory, tap Start.
3. Under Folders, open the first entry, tap Folder and grant read access. Tap Index now. Add folder adds up to 15 more. A new folder needs one tap on Restart service.
4. Under Memory, tap Memory graph to inspect the index. To search from a client that supports the Model Context Protocol (MCP), open Settings and copy the address. Set the `x-api-key` header to the local key.
5. Call the MCP tool `search` with the arguments below. Look for `repairs.md` in the results.

```json
{
  "source": "repo",
  "query": "Where did I put the spare valve?",
  "limit": 5
}
```

The example uses the local key and its default scope, `notes`. A paired assistant starts in its own scope. Add `"scopes": ["notes"]` to the arguments to search the same folder with the assistant key.

## What stays on the phone?

The Android folder picker grants read access to individual folders. The app indexes saved files, including uncommitted changes. It keeps a searchable copy of sections and their vectors in its private database. The optional Git helper indexes committed Markdown instead.

A client can forward retrieved notes to its own model provider. A switch on each folder decides whether the local client and the assistant can read it. Check [who can read and write each scope](docs/privacy.md) before pairing a client.

## How search works

The server combines keyword matches with vector similarity. A search can find a saved term verbatim or match a question phrased differently. For a folder with a supported glossary, a result can include the relationship between two terms and the Markdown lines that support it.

| You want to | Start here |
| --- | --- |
| Change the package names or connect a local client | [Build and configuration](docs/build.md) |
| Understand folders, index files, backups and restart behavior | [Behavior specification](docs/spec.md) |
| Trace a query from the client to the model | [Architecture](docs/architecture.md) |
| Compare standalone CPU, optional Hexagon and shared embeddings | [Performance and resource use](docs/performance.md) |
| Understand the design trade-offs | [Decision records](docs/adr/README.md) |
| Report a bug or propose a change | [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md) |

## Project status

The [source checks](https://github.com/smartzan63/mem0ri4n-android/actions/workflows/ci.yml) run on Linux. See the [changelog](CHANGELOG.md) for tested configurations and limits. The Android app uses the [MIT license](LICENSE.md). The [third-party notices](THIRD_PARTY_NOTICES.md) cover the model, native runtime and other dependencies.
