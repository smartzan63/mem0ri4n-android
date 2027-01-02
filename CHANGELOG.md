# Changelog

## Unreleased

Version 0.10.3 (25).

- Use three tabs: Memory, Folders and Settings.
- Open a folder on its own page, and show settings as rows instead of a column of buttons.
- Remove explanations that only filled the screens.

Version 0.10.1 (23).

- Show short messages in the app design. Failures stay until closed.
- Report the self-check result once and show the service as stopped afterwards.
- Move explanations from the main screen to About.

Version 0.10.0 (22).

- Manage 1 to 16 folders in the app: add, rename, remove, and choose which client can read each one. An upgrade keeps the existing folders, their indexes and both client keys. The build profile only fills the list of a new installation, now with one folder.
- Restart the service from the app to apply folder changes. A paired client stays connected to the Android service.
- Export the index of one folder and import it on another device with the same model.
- Save a checked backup of the database and restore it. The previous database stays until the next successful start.
- Use EmbeddingGemma 2 Q4 instead of Nomic. The first start computes the vectors of saved memories again. Index the folders afterwards.
- Rank search results with 0.9 semantic and 0.1 keyword weight.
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
