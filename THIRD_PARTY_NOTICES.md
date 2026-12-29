# Third-party software and model files

The Android app uses the [MIT license](LICENSE.md). The build fetches the core, embedding model and inference runtime separately. Their license terms apply to those components.

| Component | Source used by the build | License text |
| --- | --- | --- |
| mem0ri4n core | [0.29.0 source](https://github.com/smartzan63/mem0ri4n/tree/222ede6e7ba7bf3a6bc238d7b594b8367df1cff5) with the [Android patch](folder-index.patch) | [MIT and upstream notices](https://github.com/smartzan63/mem0ri4n/blob/222ede6e7ba7bf3a6bc238d7b594b8367df1cff5/LICENSE.md) |
| llama.cpp | [b13171 Android ARM64 binaries](https://github.com/ggml-org/llama.cpp/releases/tag/b13171) | [MIT](third-party/llama.cpp.txt) |
| cpp-httplib | [llama.cpp vendor copy](https://github.com/ggml-org/llama.cpp/tree/88405c1afe4557e6e90e078650d94d61a3a568aa/vendor/cpp-httplib) | [MIT](third-party/cpp-httplib.txt) |
| JSON for Modern C++ | [llama.cpp vendor license](https://github.com/ggml-org/llama.cpp/blob/88405c1afe4557e6e90e078650d94d61a3a568aa/licenses/LICENSE-jsonhpp) | [MIT](third-party/LICENSE-jsonhpp.txt) |
| Nomic Embed Text v1.5 | [Nomic AI, Q8_0 GGUF](https://huggingface.co/nomic-ai/nomic-embed-text-v1.5-GGUF/tree/0188c9bf409793f810680a5a431e7b899c46104c) | [Apache License 2.0](third-party/Apache-2.0.txt) |

## Inspect an APK

The [notice generator](scripts/notices.py) reads the [Android supervisor lockfile](memory/Cargo.lock) and the [pinned core lockfile](https://github.com/smartzan63/mem0ri4n/blob/222ede6e7ba7bf3a6bc238d7b594b8367df1cff5/Cargo.lock) through Cargo. It groups identical texts from Rust dependencies and includes the package names and versions. The list includes build dependencies.

To inspect the bundled texts, set `APK` to the file produced by [build.sh](build.sh) and run this command.

```sh
unzip -p "$APK" assets/NOTICE.txt | less
```

The [download script](scripts/fetch-cpu.py) verifies the upstream release digest and [per-file hashes](scripts/android.json) before the build strips debug symbols. The [payload hashes](scripts/payload.json) also cover the model and a separate optional Snapdragon layout.

If you replace the CPU executable or supply optional accelerator libraries, review their licenses and add any required notices before distributing your build. A matching hash identifies a file. It does not grant redistribution rights.
