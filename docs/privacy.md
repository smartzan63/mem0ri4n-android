# Privacy and data access

The default Android build runs search and embedding on the phone. The build downloads software and model files. Reading a folder from a cloud-backed document provider can also cause that provider to use the network.

Before you grant access, check what the folder contains, who has a client key and which provider the client uses. A folder grant, a memory scope and a client key control different things.

## What the app stores

| Input | Data kept on the phone | When it changes |
| --- | --- | --- |
| Android folder | Read grant, folder identifier, indexed text, source locations, vectors and graph data | Manual indexing or optional automatic refresh |
| Memories | Text, metadata, vectors, links and archive state | Client writes or an import |
| Import profile | Alias, profile key and a journal used to recognize repeated entries | Profile setup and imports |
| Client connection | Local and assistant keys in app-private storage | First startup and pairing |
| Model | Nomic Q8 weights bundled with the app and a working copy in private storage | Model preparation |

The [manifest](../AndroidManifest.xml) disables Android app backup. A read-only folder grant protects the source files from edits by the indexer. It still allows the app to copy their text into the index.

Removing access in Android settings stops future reads through that grant. It does not erase the existing index. To replace a folder, stop the service and confirm the replacement in the app. Before serving requests again, the app clears the replaced folder index. The primary folder and the optional Git helper have separate indexes. A Git copy of the same text can still appear in search.

## Local clients

Both keys can read more than the default search shows. A scope names a group of memories and indexed documents. A key determines which scopes a request may use.

| Credential | Default scope | Other readable scopes | Writable scope |
| --- | --- | --- | --- |
| Local key | Primary folder | Other two folders, assistant, enabled imports | Primary |
| Assistant key | Assistant | All three folders and enabled imports | Assistant |
| Import writer | Its own import | None | Its own import |

The [supervisor](../memory/src/main.rs) creates separate internal writers for the other folders. An import alias separates writes. Anyone with either client key can explicitly request that import. Check the [behavior specification](spec.md) for details.

- Pairing checks the package name and signing certificate and asks for confirmation. A client with a copied key can continue using it after disconnecting. There is no key revocation control.
- The copy buttons place a key on the Android clipboard and mark it sensitive. Paste it only into the intended client. Avoid screenshots and shared clipboard tools.
- Loopback HTTP does not authenticate the server. Another app could take the service port while the server is down. Check that the expected service is running before connecting. Avoid unattended hooks on devices with untrusted apps.
- A connected assistant can send retrieved text to its own provider. Review the client's network settings before giving it a key.

## What leaves the app

In standalone mode the Rust server sends text to a local model process. In shared mode the [provider connection](../java/SharedNomic.java) checks the configured app's certificate and passes a read-only model descriptor. That app receives query and document text for embedding. Check its privacy policy before enabling it.

The [graph view](../java/GraphPanel.java) loads a bundled page in Android WebView. Native code attaches the local key and limits requests to the selected scope and supported read routes.

A custom build includes the configured names and package identifiers. Keep the profile, signing material and custom APK private. Use invented notes in reports. For unexpected access, follow the [security policy](../SECURITY.md).
