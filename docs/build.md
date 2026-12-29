# Build on an ARM64 Android phone

The app targets Android 10 or later. The standalone build runs on the CPU and needs no companion app. It downloads [llama.cpp b13171](https://github.com/ggml-org/llama.cpp/releases/tag/b13171) and [Nomic Embed Text v1.5 Q8_0](https://huggingface.co/nomic-ai/nomic-embed-text-v1.5-GGUF/tree/0188c9bf409793f810680a5a431e7b899c46104c) at build time. Search and indexing run on the device.

The tested build environment uses an ARM64 Linux shell under Termux with access to both sets of tools.

- Linux provides Git, Rust with Cargo and the `aarch64-linux-android` target, plus a host C compiler for tests.
- Termux provides Android Clang, `llvm-ar`, `llvm-strip`, JDK 21, Python 3.11 or later, curl and zip. Check that `clang` on your PATH is the Termux compiler.
- Set `ANDROID_HOME` to an SDK with platform 34 and build tools 35.0.0. Its `aapt2` and `zipalign` must run on ARM64. Use a private, executable directory for builds.

Use a fresh checkout for this guide. If you want different folder names, [configure the deployment](#configure-a-deployment) before running the APK build.

## Prepare dependencies

From the repository root, prepare the pinned [mem0ri4n core](https://github.com/smartzan63/mem0ri4n) and dependencies once. Run the commands in the same shell.

```sh
bash prepare-core.sh
export MEMORY_PAYLOAD="$PWD/payload"
python3 -I scripts/fetch-cpu.py "$MEMORY_PAYLOAD"
(
  set -eu
  unset EMBED_MODEL_URL EMBED_MODEL_SHA256
  . core/deploy/embedder/model.env
  sh core/deploy/embedder/fetch-model.sh "$EMBED_MODEL_URL" "$EMBED_MODEL_SHA256" "$MEMORY_PAYLOAD/nomic-q8.gguf"
)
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

The default build uses a generic profile. To choose your own folders, print the example with the command below and save the JSON outside this repository. Set the file permissions to 600. Set `MEMORY_PROFILE` to its absolute path for both the build and client scripts.

```sh
python3 -I -c 'import json, runpy; print(json.dumps(runpy.run_path("memory/deployment.py")["DEFAULT"], indent=2))'
```

- `folders` lists the three exact folder names the picker accepts. Grant access to each folder separately.
- `scopes` lists the primary, second, third and assistant storage IDs in order. The local client writes to the primary scope. The assistant writes to its own scope. Both can read all four and any enabled imports.
- `repos` lists three index IDs. The primary Android folder keeps a URI-based ID. The optional Git helper uses the first repository ID and requires an absolute `checkout` path.
- `namespace` sets the app namespace. `peer` is the exact package name allowed to pair. Pairing requires a matching signature and user consent.
- `nano` identifies the optional embedding provider. To trust its signing certificate, set `NANO_SERVER_APK` to a verified provider APK at build time.

The APK contains the selected names and identifiers. Keep custom builds private. During upgrades, preserve the signing key, namespace, scope order, repository IDs and folder names. A saved mapping mismatch stops startup. Versions with no saved mapping accept the first profile they see. Check it against your previous build before installing.

## Connect from a Linux shell

The app shows its MCP endpoint under Connect a client. Configure a trusted local client with that URL and the `x-api-key` header. The optional `python3 -I connect-phone.py` command checks the local key against the configured scopes and saves it in `~/.config/mem0ri4n/android.key`. It refuses to overwrite an existing key. A client must read the key and set the header itself.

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
