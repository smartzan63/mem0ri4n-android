# Build on an ARM64 Android phone

The app targets Android 10 or later. The standalone build runs on the CPU and needs no companion app. It downloads [llama.cpp b13171](https://github.com/ggml-org/llama.cpp/releases/tag/b13171) and [EmbeddingGemma 2 UD-Q4_K_XL](https://huggingface.co/unsloth/embeddinggemma-2-GGUF/tree/031f0d4b35536f69ab3509d4893c923264fcf253) at build time. Search and indexing run on the device.

The tested build environment uses an ARM64 Linux shell under Termux with access to both sets of tools.

- Linux provides Git, Rust with Cargo and the `aarch64-linux-android` target, plus a host C compiler for tests.
- Termux provides Android Clang, `llvm-ar`, `llvm-strip`, JDK 21, Python 3.11 or later, curl and zip. Check that `clang` on your PATH is the Termux compiler.
- Set `ANDROID_HOME` to an SDK with platform 34 and build tools 35.0.0. Its `aapt2` and `zipalign` must run on ARM64. Use a private, executable directory for builds.

Use a fresh checkout for this guide. Folders are managed in the app. If you want other package names or first scope IDs, [configure the deployment](#configure-a-deployment) before running the APK build.

## Prepare dependencies

From the repository root, prepare the pinned [mem0ri4n core](https://github.com/smartzan63/mem0ri4n) and dependencies once. Run the commands in the same shell.

```sh
bash prepare-core.sh
export MEMORY_PAYLOAD="$PWD/payload"
python3 -I scripts/fetch-cpu.py "$MEMORY_PAYLOAD"
```

Download the model into the payload directory. The script keeps the file only if its hash matches.

```sh
sh core/deploy/embedder/fetch-model.sh \
  https://huggingface.co/unsloth/embeddinggemma-2-GGUF/resolve/031f0d4b35536f69ab3509d4893c923264fcf253/embeddinggemma-2-UD-Q4_K_XL.gguf \
  ea905fd08e8061db77a0031cbb5096d459d7cfd2bdd0ad2ba66e483f16719493 \
  "$MEMORY_PAYLOAD/eg2-q4.gguf"
```

## Build and sign

Test the deployment settings and package checks, then build the APK.

```sh
python3 -I memory/tests/deployment.py
python3 -I memory/tests/package_test.py
cargo test --locked --manifest-path memory/Cargo.toml -j 2
bash build.sh
```

The first build directory printed by the script contains the generated manifest, Java sources and native workers. The last line gives the APK hash and path. The default APK is unsigned. To sign locally, set `MEMORY_SIGNING_DIR` to a private directory outside the checkout containing `release.p12` and its password file `pass` before building. Keep the same key for upgrades.

The build checks dependency hashes, strips debug symbols and checks the final model, DEX, libraries, assets and 16 KB alignment. It includes notices in `assets/NOTICE.txt`. CI runs the host checks without signing credentials. Review the licenses of any custom dependencies before distributing a binary.

Install a signed APK with the Android package installer, then follow the [first search](../README.md#try-a-search). If you need a new signing key, follow the [Android signing guide](https://developer.android.com/studio/publish/app-signing). Keep your key and password out of the repository.

## Optional hardware acceleration

An existing Snapdragon deployment can use a separate payload directory with a self-contained CPU server named `libllama.so`, the same model and the complete `snapdragon/` set in [the reference hashes](../scripts/payload.json). For a custom CPU executable, set `MEMORY_CPU_SHA256` to its verified digest. The app attempts Hexagon first when that set is present. If Hexagon fails during startup, the app retries on the CPU. Keep this layout separate from the downloaded `cpu/` bundle.

## Configure a deployment

The default build uses a generic profile. To choose your own package names and first folders, print the example with the command below and save the JSON outside this repository. Set the file permissions to 600. Set `MEMORY_PROFILE` to its absolute path for both the build and client scripts.

```sh
python3 -I -c 'import json, runpy; print(json.dumps(runpy.run_path("memory/deployment.py")["DEFAULT"], indent=2))'
```

- `folders` lists 1 to 16 display names for the first folder list of a new installation. The app manages the list after that.
- `scopes` lists one storage ID per folder and the assistant ID at the end. The local client writes to the first scope. The assistant writes to its own scope.
- `repos` lists one index ID per folder. The primary Android folder keeps a URI-based ID. The optional Git helper uses the first repository ID and requires an absolute `checkout` path.
- `namespace` sets the app namespace. `peer` is the exact package name allowed to pair. Pairing requires a matching signature and user consent.
- `nano` identifies the optional embedding provider. To trust its signing certificate, set `NANO_SERVER_APK` to a verified provider APK at build time.

The APK contains the selected names and identifiers. Keep custom builds private. During upgrades, preserve the signing key and the namespace. An installation from 0.8.5 or later keeps its own folder list. An older one takes the list from the build, so check the profile against your previous build before installing.

## Connect from a Linux shell

The app shows its MCP endpoint under Connect a client. Configure a trusted local client with that URL and the `x-api-key` header. The optional `python3 -I connect-phone.py` command checks that the local key opens the first scope of the profile and saves it in `~/.config/mem0ri4n/android.key`. It refuses to overwrite an existing key. A client must read the key and set the header itself.

Read the [loopback limitations](privacy.md#local-clients) before saving a key or enabling automatic indexing.

## Optional Git indexing in Termux

Use this for committed Markdown on the main branch. Set `checkout` in your private profile and export the same `MEMORY_PROFILE` and `MEMORY_PAYLOAD` you used to build the app. Copy the core executable from the build directory printed by `build.sh` into a fresh payload slot. The helper checks its digest before running it.

```sh
# Set WORK to the build directory printed before the compiler output.
export MEMORY_CORE_SHA256="$(sha256sum "$WORK/package/lib/arm64-v8a/libmem0ri4n.so" | cut -d' ' -f1)"
cp -n "$WORK/package/lib/arm64-v8a/libmem0ri4n.so" "$MEMORY_PAYLOAD/"
python3 -I index-home.py --check
```

With the service running, use `--index` to catch up. The optional `--install` saves a local key and a worker snapshot in private Termux storage and installs Git hooks. It requires a private hooks directory and refuses to replace conflicting files.
