# Security policy

## Report a vulnerability

Keep the details out of public issues and pull requests. Examples include a client reading a restricted scope, a key appearing in a log, or an untrusted app receiving text for embeddings.

Check the repository's Security tab. If GitHub offers Report a vulnerability, use that private form. Otherwise, open an issue asking only for a private contact channel. Wait for a private channel before sharing details.

In the private report, include the following information.

- The commit or app version, device model, and Android version.
- The affected operation and the access a person or app needs to trigger it.
- The result you observed and the data or permissions at risk.
- Steps to reproduce the problem using invented notes and a test profile.

Keep keys, signing files, real notes, and database copies out of the report. If possible, say whether you reproduced the problem on `main`.

## Local access

Review the [privacy guide](docs/privacy.md) and [client setup](docs/build.md#connect-from-a-linux-shell) before connecting an app. Both client keys grant read access to the folders shared with that client and to enabled personal imports. Stopping the service leaves the keys valid for the next start. The app has no key revocation control.
