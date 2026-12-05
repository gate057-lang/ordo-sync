# Ordo – sync and data layer

This repository publishes **every part of [Ordo](https://github.com/gate057-lang/ordo-releases) that moves your data over the network**, so the privacy claim can be checked instead of trusted:

> No Ordo account. Your notes and projects are stored on your devices and synced only through **your own storage**: your private iCloud database (Apple CloudKit) or – in testing – a folder “Ordo” in your own Google Drive. The only Ordo server is a small **relay for teams**: it passes end-to-end encrypted changes between team members and never sees your content.

The rest of the app (screens, editor, widgets) is developed in a private repository. It never talks to the network itself – it reads and writes the local store that the code below syncs.

## What is here

| File | Platform | What it does | Network destination |
|---|---|---|---|
| [`apple/CloudSync.swift`](apple/CloudSync.swift) | iPhone, iPad, Mac | Syncs pages with Apple's `CKSyncEngine` (private database for your own pages, shared database for projects you were invited to); conflict handling, sharing | Apple iCloud (CloudKit), via the system frameworks |
| [`apple/Models.swift`](apple/Models.swift) | iPhone, iPad, Mac | The data model that is synced (`Page`, blocks, databases) and how the iCloud environment is chosen | – |
| [`apple/Updater.swift`](apple/Updater.swift) | developer builds only | Update check for builds installed from Xcode. The whole file is inside `#if DEBUG`, so it is **not part of TestFlight or App Store builds** | `api.github.com` (developer builds only) |
| [`android/CloudKitClient.kt`](android/CloudKitClient.kt) | Android | CloudKit Web Services client: Apple ID sign-in, list zones, fetch and upload changes, accept invitations | `api.apple-cloudkit.com` |
| [`android/Repository.kt`](android/Repository.kt) | Android | Local store and sync logic (conflicts by modification time, inbox merge) | – (uses the client above) |
| [`android/Model.kt`](android/Model.kt) | Android | The same data format as the Apple apps | – |
| [`android/AppUpdater.kt`](android/AppUpdater.kt) | Android (APK from GitHub) | Checks the public release page for a new version and downloads the APK. Disabled in the Google Play build | `api.github.com`, GitHub release downloads |
| [`docs/SYNC.de.md`](docs/SYNC.de.md) | all | The record format in CloudKit (in German) | – |
| [`apple/DriveSync.swift`](apple/DriveSync.swift) | iPhone, iPad, Mac | *In testing:* storage option Google Drive – Google sign-in (OAuth with PKCE, no client secret, tokens only in the device keychain) and sync of one JSON file per page in the folder “Ordo” | `accounts.google.com`, `oauth2.googleapis.com`, `www.googleapis.com` |
| [`android/GoogleAuth.kt`](android/GoogleAuth.kt) | Android | *In testing:* Google sign-in (OAuth with PKCE), tokens encrypted with the Android Keystore | `accounts.google.com`, `oauth2.googleapis.com` |
| [`android/DriveClient.kt`](android/DriveClient.kt) | Android | *In testing:* Google Drive sync (folder “Ordo”, scope `drive.file` – Ordo can only see files it created) | `www.googleapis.com` |
| [`android/SyncBackend.kt`](android/SyncBackend.kt) | Android | Common interface for all storage options | – |
| [`docs/MULTICLOUD.de.md`](docs/MULTICLOUD.de.md) | all | Plan and file format for storage options besides iCloud (in German) | – |
| [`apple/RelaySync.swift`](apple/RelaySync.swift) | iPhone, iPad, Mac | **Teams across clouds:** create, join and leave teams, encrypt pages with AES-GCM before they leave the device, exchange them through the relay | `ordo.moducura.de/relay` |
| [`android/RelayClient.kt`](android/RelayClient.kt) | Android, Windows | The same team protocol for Android and Windows (Windows reuses this code): key and invite link, encryption, relay requests | `ordo.moducura.de/relay` |
| [`relay-server/`](relay-server/) | server | The relay itself (Node.js + SQLite): stores only ciphertext per team, checks an HMAC-derived access hash, deletes everything when a team is disbanded. With tests | – |
| [`docs/TEAM-RELAY.de.md`](docs/TEAM-RELAY.de.md) | all | Team protocol and threat model (in German) | – |
| [`windows/GoogleAuth.kt`](windows/GoogleAuth.kt) | Windows | Google sign-in for the desktop (OAuth loopback with PKCE) | `accounts.google.com`, `oauth2.googleapis.com` |
| [`windows/AppUpdater.kt`](windows/AppUpdater.kt) | Windows | Checks the public release page for a new Windows version (x64 / ARM64) | `api.github.com`, GitHub release downloads |

The Apple Watch app and widgets get their data from the iPhone app (WatchConnectivity and a shared app group on the device) – no network.

## How to verify

- **Read the code:** the only network destinations are your storage (Apple CloudKit or Google Drive), the team relay on `ordo.moducura.de` (only when you use teams, only ciphertext) and, for update checks, GitHub. There is no analytics or crash-reporting SDK.
- **How team encryption works:** the team key is created on the device and travels only in the fragment of the invite link (`…/t/<team>#<key>`), which browsers never send to a server. The relay stores `base64(nonce ‖ AES-GCM ciphertext ‖ tag)` and an access hash derived with HMAC-SHA256 – it cannot decrypt anything. Removing a member rotates the key.
- **Watch the traffic:** run Ordo for Android with a proxy such as mitmproxy or HTTP Toolkit, or use the *App Privacy Report* on iPhone (Settings → Privacy & Security). You should see only Apple or Google, the team relay if you use teams, and GitHub for updates.
- **App Store label:** *Data Not Collected*.
- **API tokens:** the CloudKit API token used by Android is injected at build time (`BuildConfig.CK_TOKEN_*`) and is not in this repository. It only identifies the app to Apple; your content is protected by your Apple ID sign-in (`ckWebAuthToken`).

## Is this the code in the release builds?

Every file here is copied unchanged from the private Ordo repository by a script; each commit names the source revision. Comments in the code are in German.

## License

Published for review and audit. © 2026 ModuCura · Markus Meyer. All rights reserved – you may read, run and analyse this code to verify Ordo's privacy behaviour, but not redistribute or reuse it in other products. Questions: [ordo.moducura.de/en/support.html](https://ordo.moducura.de/en/support.html)
