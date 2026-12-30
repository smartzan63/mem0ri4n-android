# Android behavior specification

These checks describe what a client or app user can observe. The [architecture](architecture.md) traces a request through the processes. The [decision records](adr/README.md) explain the trade-offs.

## Start and stop

| Action or event | Expected result |
| --- | --- |
| Run self-check while stopped | A server starts on a temporary port. The embedding probe must reject anonymous access with HTTP 401 and return a working embedding model for an authenticated probe. The check exits. |
| Tap Start | The service runs the same checks before reporting readiness. It can keep running after the activity closes. |
| Connect a paired client while stopped | A valid connection starts the service. Binder reports lifecycle status. Memory requests use authenticated MCP over loopback HTTP. |
| Disconnect the last client | A client-owned run stops. A manual run continues. Selecting “Keep running after the paired client disconnects” gives the running service manual ownership. |
| Tap Restart service | The app starts a new server process with the saved folder settings. The Android service and the binding of a paired client stay. The client sees “starting”, then “ready”. Requests fail in between. |
| Lose the supervisor during a run | While an owner remains, the service retries with increasing delays from 1.5 seconds to 5 minutes. A minute of readiness resets the backoff. |
| Tap Stop | The service cancels pending retries and asks the supervisor to exit. |

See [Engine](../java/Engine.java), [MemoryLink](../java/MemoryLink.java) and the [startup probes](../memory/src/main.rs).

## Client access

A scope groups memories and repository data. Each folder in the app has one scope. The first folder is the primary one.

| Credential | Default read | Allowed explicit reads | Write |
| --- | --- | --- | --- |
| Local | Primary folder scope | Folders with “Local client can read”, assistant and enabled personal imports | Primary folder scope |
| Assistant | Assistant scope | Folders with “Assistant can read” and enabled personal imports | Assistant scope |
| Internal secondary folder writer | Its folder scope | Its folder scope | Its folder scope |
| Personal import writer | Its import scope | Its import scope | Its import scope |
| Startup probe | Empty probe scope | Empty probe scope | None |

A search drops unauthorized names from the requested `scopes` array. If no authorized names remain, it uses the default read scope. A malformed array fails. Choosing a read scope never redirects a write. In particular, both user-facing keys can read imported notes when explicitly requested. The local client can always read the primary folder. The server reads these rights at its start, so a changed switch needs a restart. Until then the old rights apply, and the app says so.

[Pairing](../java/Pair.java) requires the configured app, a matching signature and user consent. The [service](../java/Engine.java) checks the connecting package and proof of the assistant key. A bind alone cannot create credentials. The [Rust grant tests](../memory/src/main.rs) cover read and write boundaries.

## Embedding availability

- In standalone mode the gateway can release an unused worker after 30 seconds. The next request starts a worker again. The memory server stays open.
- A Snapdragon build accepts HTP startup only after detecting all 25 layers and the HTP model buffer. Failed HTP startup falls back to CPU.
- Shared mode requires a trusted provider. If setup fails or times out, the app starts standalone mode. If an established connection breaks, the supervisor exits and the service applies the restart rules above.
- A slow shared request can trigger several wake attempts. The relay sends one embedding POST. The [delayed response test](../memory/tests/shared_nomic.py) checks this distinction.

See [worker startup](../memory/src/nomic.rs), [idle handling](../memory/src/idle.rs), [provider binding](../java/SharedNomic.java) and [request forwarding](../memory/src/shared.rs).

## Folder list

The app keeps 1 to 16 folders in its [saved list](../java/FolderList.java). The build profile fills this list on a new installation only. A later build with another profile does not change it.

- Add folder asks for a folder and a name. It shows the scope ID made from the name. IDs use lowercase letters, digits and hyphens and are unique. They never match the assistant scope, `health-probe` or an `import-` scope.
- Rename changes the display name. Clients use the scope ID, so it stays.
- Remove asks first. It takes the folder out of the list, and the next start deletes the index of that folder only. Files and saved memories stay. Memories in the removed scope become unreadable until a folder with the same scope ID exists again. The primary folder cannot be removed.
- After an upgrade from any version between 0.8.5 and 0.9.0, the saved mapping becomes the list with the same IDs, folder grants, automatic refresh settings and pending replacements. The [list test](../memory/tests/FolderListTest.java) covers this.

## Folder indexing and replacement

1. Choose a folder in [the list](../java/FolderPanel.java). Android must grant persistent read access. The same folder cannot be used twice.
2. Check its status. The app reads the files to compare fingerprints. This step requires no new vectors and leaves the index unchanged.
3. Index a nonempty snapshot. A successful update reuses unchanged sections and removes paths missing from that snapshot. An empty scan cannot erase the previous index. An interrupted write leaves the index marked dirty.
4. To replace the tree, stop the service and wait for active transfers and indexing to finish. Confirm the new selection. Automatic indexing turns off for that folder.
5. On the next start the supervisor removes the replaced folder's derived index in a transaction before accepting clients. It preserves saved memories, the primary Git index and other folders. Repeating startup with the same replacement token preserves newly indexed data.

The [scanner](../memory/src/folder.rs) accepts UTF-8 files ending in `.md`, except `index.md` and `INDEX.md`. It skips selected directories including version control data and build output. It allows up to 20,000 visited directories and 20,000 candidate files, 8 MiB per file and 64 MiB total.

The optional [refresh receiver](../java/RefreshReceiver.java) checks a nonce against a marker file in an enabled tree. A successful response means the refresh was requested. Check the [index status](../java/HomeIndex.java) to see whether it finished.

## Index files

Export index writes the index of one folder to a gzip file: file paths relative to the folder, sections, vectors, text hashes, frontmatter, the glossary graph, the model name and the vector size. It holds no memories, keys, absolute paths or names of other folders. A folder needs a complete index first.

Import index replaces the index of the chosen folder in one transaction. The [importer](../memory/src/archive.rs) treats the file as untrusted. It checks the format, model, vector size, vector values, paths, limits and a closing digest. Any error keeps the old index. An index from another model is refused.

An imported index shows Update available until Index now has compared it with the files on this device. Unchanged sections keep their vectors, so only different text needs the model.

## Backup and restore

Save a backup copies the database while the service runs, checks the copy and writes it to the place you choose. The [backup](../memory/src/backup.rs) holds all memories, indexes, scope IDs, folder names and read switches. It is not encrypted. It holds no client keys, folder grants or Markdown files.

Restore a backup needs a stopped service.

1. The app copies the chosen file and checks its integrity, schema version, vector size and database code. It migrates the copy. A failure here changes nothing.
2. The app shows the number of memories and sections and asks before it replaces the database.
3. The current database stays as a second copy until the next successful start. Until then Undo the last restore brings it back.
4. Folders from the backup join the folder list. Grants and switches on this device stay. A folder that is not in the backup stays if it has a selected folder. Index it again. Choose the folder again for each entry that says Not selected.

A backup made with another embedding model computes the memory vectors again at the next start. Index the folders after that.

## Imports and upgrades

[Personal imports](../java/PersonalImport.java) use a separate scope per alias. Restart after adding a profile to activate its writer. Preview up to 50 lines with at most 5,000 characters per entry and 32,000 total. Use a stable ID followed by a tab and text to track edits. Plain lines use a content hash for identity.

[Save](../java/ImportBatch.java) repeats the comparison and rejects a stale preview. Missing lines never delete memories. A batch can finish partially. After an uncertain write, review held items before retrying. The [batch tests](../memory/tests/ImportBatchTest.java) exercise these cases.

[Private archive import](../java/Transfer.java) runs while the service is stopped. [Restore](../memory/src/restore.rs) requires an existing database with an empty assistant scope and a compatible archive. It validates links and writes the archive in one transaction.

Before 0.10.0, a build with another profile refused to start. The app now ignores the profile once it has a folder list. An installation without a saved mapping (before 0.8.5) takes its first list from the build profile, so check that profile before upgrading such an installation.
