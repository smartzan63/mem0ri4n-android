# Contribute to mem0ri4n for Android

Use an issue to report a bug or suggest a change. For a change to the data format, permissions, or client protocol, describe the use case before writing code. Follow the [code of conduct](CODE_OF_CONDUCT.md) in project discussions.

## Reproduce a problem safely

Use a test folder with invented notes. For example, put the sentence "The spare valve is in the blue drawer" in a Markdown file. Describe how you indexed it, the query you tried, and the result you expected.

Check the [privacy guide](docs/privacy.md) before sharing any output. Leave out keys, private paths, database files, and screenshots of personal notes. If a client can read data outside its permissions, follow the [security policy](SECURITY.md).

## Run the host checks

Use a Linux shell with Bash, Git, Python 3.11 or later, Rust, Cargo, and a C compiler. These checks need no Android device, signing key, or model.

From the repository root, prepare the pinned core once per fresh checkout.

```sh
bash prepare-core.sh
```

The script applies `folder-index.patch` to a separate checkout in `core/`. If you change the core integration, update the patch. Verify that it applies in a fresh checkout. Git ignores edits inside `core/`.

Run the checks from the same directory.

```sh
bash -n build.sh
bash -n prepare-core.sh
python3 -I memory/tests/deployment.py
python3 -I memory/tests/package_test.py
cargo test --locked --manifest-path memory/Cargo.toml -j 2
```

The [CI workflow](.github/workflows/ci.yml) also generates the graph page and collects dependency notices.

## Test Android changes

Follow the [build and setup guide](docs/build.md) to build the APK. For changes to indexing or search, run the self-check and index a test folder. Report the device model, Android version, and backend shown by the self-check.

For a folder replacement fix, try two folders with the same name under different parents. Give each folder a unique phrase. After replacement and indexing, check that only the second phrase appears in search results.

## Open a pull request

- Keep the change focused. Explain the problem and how you checked the fix.
- Add a regression test when possible. Update the [behavior spec](docs/spec.md) if the app behaves differently.
- List the checks that passed and any checks you could not run.
- Leave out generated files, model weights, native binaries, deployment profiles, and signing material.

Contributions to this project use the [MIT license](LICENSE.md).
