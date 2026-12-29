# Android behavior specification

These checks describe what a client or app user can observe. The [architecture](architecture.md) traces a request through the processes. The [decision records](adr/README.md) explain the trade-offs.

## Start and stop

| Action or event | Expected result |
| --- | --- |
| Run self-check while stopped | A server starts on a temporary port. The embedding probe must reject anonymous access with HTTP 401 and return a working Nomic model for an authenticated probe. The check exits. |
| Tap Start | The service runs the same checks before reporting readiness. It can keep running after the activity closes. |
| Connect a paired client while stopped | A valid connection starts the service. Binder reports lifecycle status. Memory requests use authenticated MCP over loopback HTTP. |
| Disconnect the last client | A client-owned run stops. A manual run continues. Selecting “Keep running after the paired client disconnects” gives the running service manual ownership. |
| Lose the supervisor during a run | While an owner remains, the service retries with increasing delays from 1.5 seconds to 5 minutes. A minute of readiness resets the backoff. |
| Tap Stop | The service cancels pending retries and asks the supervisor to exit. |

See [Engine](../java/Engine.java), [MemoryLink](../java/MemoryLink.java) and the [startup probes](../memory/src/main.rs).

## Client access

A scope groups memories and repository data. The deployment profile sets the scope names. The table uses roles so it also applies to custom profiles.

| Credential | Default read | Allowed explicit reads | Write |
| --- | --- | --- | --- |
| Local | Primary folder scope | All three folder scopes, assistant and enabled personal imports | Primary folder scope |
| Assistant | Assistant scope | All three folder scopes, assistant and enabled personal imports | Assistant scope |
| Internal secondary folder writer | Its folder scope | Its folder scope | Its folder scope |
| Personal import writer | Its import scope | Its import scope | Its import scope |
| Startup probe | Empty probe scope | Empty probe scope | None |

A search drops unauthorized names from the requested `scopes` array. If no authorized names remain, it uses the default read scope. A malformed array fails. Choosing a read scope never redirects a write. In particular, both user-facing keys can read imported notes when explicitly requested.

[Pairing](../java/Pair.java) requires the configured app, a matching signature and user consent. The [service](../java/Engine.java) checks the connecting package and proof of the assistant key. A bind alone cannot create credentials. The [Rust grant tests](../memory/src/main.rs) cover read and write boundaries.

## Embedding availability

- In standalone mode the gateway can release an unused worker after 30 seconds. The next request starts a worker again. The memory server stays open.
- A Snapdragon build accepts HTP startup only after detecting all 13 layers and the HTP model buffer. Failed HTP startup falls back to CPU.
- Shared mode requires a trusted provider. If setup fails or times out, the app starts standalone mode. If an established connection breaks, the supervisor exits and the service applies the restart rules above.
- A slow shared request can trigger several wake attempts. The relay sends one embedding POST. The [delayed response test](../memory/tests/shared_nomic.py) checks this distinction.

See [worker startup](../memory/src/nomic.rs), [idle handling](../memory/src/idle.rs), [provider binding](../java/SharedNomic.java) and [request forwarding](../memory/src/shared.rs).

## Folder indexing and replacement

1. Select a folder with the configured name. [The picker](../java/FolderPanel.java) compares the part of the tree document ID after the last slash or colon. Android must grant persistent read access.
2. Check its status. The app reads the files to compare fingerprints. This step requires no new vectors and leaves the index unchanged.
3. Index a nonempty snapshot. A successful update reuses unchanged sections and removes paths missing from that snapshot. An empty scan cannot erase the previous index. An interrupted write leaves the index marked dirty.
4. To replace the tree, stop the service and wait for active transfers and indexing to finish. Confirm the new selection. Automatic indexing turns off for that slot.
5. On the next start the supervisor removes the replaced folder's derived index in a transaction before accepting clients. It preserves saved memories, the primary Git index and other slots. Repeating startup with the same replacement token preserves newly indexed data.

The [scanner](../memory/src/folder.rs) accepts UTF-8 files ending in `.md`, except `index.md` and `INDEX.md`. It skips selected directories including version control data and build output. It allows up to 20,000 visited directories and 20,000 candidate files, 8 MiB per file and 64 MiB total.

The optional [refresh receiver](../java/RefreshReceiver.java) checks a nonce against a marker file in an enabled tree. A successful response means the refresh was requested. Check the [index status](../java/HomeIndex.java) to see whether it finished.

## Imports and upgrades

[Personal imports](../java/PersonalImport.java) use a separate scope per alias. Restart after adding a profile to activate its writer. Preview up to 50 lines with at most 5,000 characters per entry and 32,000 total. Use a stable ID followed by a tab and text to track edits. Plain lines use a content hash for identity.

[Save](../java/ImportBatch.java) repeats the comparison and rejects a stale preview. Missing lines never delete memories. A batch can finish partially. After an uncertain write, review held items before retrying. The [batch tests](../memory/tests/ImportBatchTest.java) exercise these cases.

[Private archive import](../java/Transfer.java) runs while the service is stopped. [Restore](../memory/src/restore.rs) requires an existing database with an empty assistant scope and a compatible archive. It validates links and writes the archive in one transaction.

Keep the deployment profile with the build configuration. [IndexScopes](../java/IndexScopes.java) saves the ordered scope names, repository IDs and folder labels on first configuration. A later mismatch blocks startup without automatic retries. Rebuild with the original mapping. An installation with no saved mapping accepts the first one supplied, so check the profile before upgrading.
