# Android design decisions

These decisions describe the implementation in this tree. See the [request flow](../architecture.md) and [observable behavior](../spec.md) for the corresponding checks.

## 1. Who owns a running server?

A paired app needs memory while connected. A user who starts the service manually expects it to survive a disconnect.

[Engine](../../java/Engine.java) tracks manual ownership separately from the Binder connection. A client can start a bound run and the user can take ownership without restarting the server. Only a manual run asks Android for sticky restart behavior.

This requires two lifecycle checks when a worker fails. The service must still have an owner and the user must not have requested a stop. A foreground notification alone tells a client nothing about readiness.

## 2. Why separate reading from writing?

A single search can span several projects. A write needs one unambiguous destination.

[The supervisor](../../memory/src/main.rs) grants each writer one destination and a list of readable scopes. The local and assistant keys can search across projects. An import writer can access only its own profile.

Both user-facing keys can therefore read the same private material when asked. Treat either key as access to every readable scope. Giving an import its own scope protects it from unrelated writes.

## 3. Why keep a gateway in front of the model?

Keeping a model loaded between occasional searches costs memory. Restarting the entire service to reclaim that memory would interrupt clients.

[The standalone gateway](../../memory/src/idle.rs) holds the endpoint while the model worker can exit. This saves resident memory at the cost of a cold start on the next search. [Shared mode](../../java/SharedNomic.java) can instead reuse a trusted app's worker. That app receives the text being embedded, so the build pins its signing identity.

The [relay](../../memory/src/shared.rs) wakes a slow provider through Binder while one HTTP request remains in flight. This avoids duplicate inference at the cost of waiting for that request to finish or time out.

## 4. Why read folders through Android?

A document provider can expose files without a usable filesystem path. A URI grant also lets the user choose exactly which tree the app can read.

[FolderReader](../../java/FolderReader.java) handles provider calls under that grant. [Rust](../../memory/src/folder.rs) walks the tree through a private socket and limits the scan size. The same indexer can process saved files before a Git commit.

The cost is a full content read even for a status check. A provider failure must stop the scan because an incomplete file list could otherwise remove valid search results.

## 5. What can change across upgrades?

Renaming a scope can silently redirect writes. Replacing the tree of a folder is a deliberate user action with a narrower effect.

[IndexScopes](../../java/IndexScopes.java) keeps the folder list in the app since 0.10.0. Scope and repository IDs never change after a folder is added. [FolderPanel](../../java/FolderPanel.java) records a confirmed replacement separately. [The supervisor](../../memory/src/folder.rs) commits the cleanup and its token together, so a restart cannot repeat the cleanup after a successful reindex.

The build profile cannot change an existing list. A confirmed folder replacement needs a fresh index, and searches can miss that folder until the index finishes.
