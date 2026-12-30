# Performance and resource use

## Choose a provider

| Configuration | What runs on the phone | What to check |
| --- | --- | --- |
| Standalone CPU | The app starts the bundled ARM64 llama.cpp worker | Run self-check and look for CPU in the result. |
| Optional Snapdragon | The worker tries Hexagon and can fall back to CPU during startup | Check the reported backend. The NPU path checks for an HTP buffer and 25 of 25 layers offloaded. |
| Shared model | A trusted companion app serves embeddings | Include the provider process when measuring memory. The app's charts cannot account for it. |

The default [build](build.md) includes the CPU runtime. The other configurations require additional files or a separate provider. A device with a supported chip still needs the matching runtime.

## What the charts measure

The Resources panel shows about one minute of history. The [sampler](../memory/src/resources.rs) reads Linux process counters every two seconds for the Rust supervisor, the server, the local model worker when present and the Android app process when available.

CPU usage is processor time divided by elapsed time. One fully busy core corresponds to 100%. Multiple active cores can exceed 100%. RAM is the sum of resident pages. Shared pages can count more than once. These numbers do not measure energy use.

The [standalone gateway](../memory/src/idle.rs) can release the model after 30 seconds of inactivity. The server stays available. A search that needs embeddings can take longer while the model loads again.

## Move an index instead of computing it

The first index run spends most of its time on vectors. A faster phone can do that work: export the index of a folder there and import it on the slower phone. Index now then computes vectors only for text that differs. Both apps need the same embedding model.

## Size of the CPU build

The reference unsigned ARM64 APK for [0.8.5 source](https://github.com/smartzan63/mem0ri4n-android/commit/5820f068a3597e1de604397a404b57e6db13a9ee) measured 189.7 MiB. This version used the Nomic model. The table uses uncompressed ZIP entry sizes, rounded independently. The APK also includes alignment padding and ZIP metadata.

| Contents | MiB |
| --- | ---: |
| Nomic Embed Text v1.5 Q8_0 | 139.4 |
| ARM64 inference libraries and worker | 29.6 |
| Rust supervisor and memory server | 20.0 |
| DEX, resources, notices and other entries | 0.6 |

The [Android service](../java/Engine.java) prepares a working copy of the model on first use. Allow space for that copy, the extracted native libraries and the growing database. APK size alone cannot predict installed storage or RAM.

## Compare two builds

1. Use the same device, profile, folder contents and power mode. Record the Android version, starting temperature and whether the app stays in the foreground.
2. Start with an unindexed test folder. Record the Markdown byte count, file count and elapsed time until indexing finishes. Report the first index separately from a refresh with unchanged files.
3. Run a fixed set of queries from the same client. Record elapsed time to the complete MCP response. Separate the first query after model unload from warm queries.
4. Check the result paths and headings before comparing latency. Report the number of queries, median warm time, backend and any fallback.
5. For shared mode, measure both apps. Keep query text, database files and client keys out of benchmark reports.

The local checks for this source release exercised the packaged CPU worker and a simulated shared provider. They do not establish a speed ranking across providers.
