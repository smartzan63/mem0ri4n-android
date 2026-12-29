# Changelog

## Unreleased

- Fetch the full locked dependency graphs before collecting Android license notices offline in CI.
- Add a first-search example, build instructions, access rules, architecture notes and a guide to reading the resource charts.

## 0.8.5 (20) · First public source

[Source commit](https://github.com/smartzan63/mem0ri4n-android/commit/5820f068a3597e1de604397a404b57e6db13a9ee) · [Build guide](docs/build.md)

- Run the Rust memory server and Nomic Q8 on an ARM64 Android phone. The standalone build includes a CPU backend.
- Select up to three Markdown folders. Check the index, refresh saved changes and explore the graph from the app.
- Give local and assistant clients separate write scopes. Review personal imports before applying them.
- Replace a folder while the service is stopped. The next start clears the old folder index while preserving saved memories and the separate Git index.
- Configure folder names, scope IDs, allowed clients and the optional embedding provider outside the source tree.
- Verify model and runtime hashes, APK contents, ARM64 alignment and bundled notices.

### Verification and limits

The packaged workers passed a CPU self-check on a Galaxy S26 Ultra. Separate checks used a simulated shared provider and a test database for imports and folder replacement. The first public commit contains source only. The installed UI and upgrades with this build still need device tests. A client with a copied key retains access after disconnecting. See [privacy and data access](docs/privacy.md).
