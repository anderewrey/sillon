# Security audit: Sillon v1.7.0 (Android)

Date: 2026-11-25. Scope: source at commit `e7b800a` (tag `v1.7.0`) of
https://github.com/Inobody92/sillon, and the release asset `Sillon-1.7.0.apk`.
Method: static review only (source read-through, merged manifest and bytecode strings of the APK,
build pipeline and git history). Nothing was built, run or installed.

## Verdict

**No evidence of malicious behaviour in this commit and this APK.**

- The APK is provably the CI build of the audited commit.
- The app talks only to your NAS, Synology's QuickConnect directory (only if you use a QuickConnect ID),
  GitHub (update check) and an optional server you configure yourself.
- It contains no telemetry, no code loading and no installer.

It does have security **weaknesses**. The main one is that any other app on the phone can obtain your
current DSM session id (§3, F1). This is "no malicious code found", not "safe": see §5 for what you
still have to trust.

## 1. Provenance of the APK

| Check | Result |
|---|---|
| Tag `v1.7.0` → commit | `e7b800abdb66…` (the audited commit) |
| Workflow run | "Release", push of tag `v1.7.0`, head SHA `e7b800a`, success |
| Asset uploader | `github-actions[bot]` (also for v1.5.0, v1.5.1, v1.6.0) |
| APK SHA-256 | `eadb8113bf4393b5f3ae474dd2d34522b3e6379f4c756241ae97e8203eb517d8`, equal to GitHub's digest and the attached `.sha256` |
| Signature | Valid (APK Signature Scheme v2), 1 signer, `CN=Sillon`, RSA 4096 |
| Signing cert SHA-256 | `76f1412cca2e534f2966a93d4d7342602d269654074e92a2d9c0fdf83d702a54`. Same for v1.5.0 and v1.6.0; the release workflow refuses to publish an APK signed with any other key (`release.yml:67-73`) |
| Debuggable / test-only | No |
| Native code | Only `libandroidx.graphics.path.so` (an AndroidX Compose component) |

Limit: R8 shrinking prevents a class-by-class comparison of the APK with the source without rebuilding.
The bytecode strings (hosts, URLs, SDK names) match the source.

## 2. What the app can do

**Permissions (merged manifest of the APK)**: INTERNET, ACCESS_NETWORK_STATE, FOREGROUND_SERVICE
(+ MEDIA_PLAYBACK, DATA_SYNC), POST_NOTIFICATIONS, WAKE_LOCK and RECEIVE_BOOT_COMPLETED (both from
WorkManager). No microphone, storage, contacts, location, phone or install-packages permission.

**Network egress** (source and APK strings agree):

| Destination | When | What is sent |
|---|---|---|
| Your NAS (HTTPS only, HTTP refused) | Always | Account, password, OTP, device token, session id |
| `global.quickconnect.to` + `<id>.quickconnect.to` | Only with a QuickConnect ID | The QuickConnect ID |
| `api.github.com/repos/Inobody92/sillon/releases/latest` | At most every 12 h, can be turned off | Nothing but the request (`User-Agent: Sillon`); reveals your IP to GitHub |
| Your own "download server" | Only if you configure one (no default) | Bearer token, searches, links you paste |

**Not present** (searched in source and APK): analytics, crash reporting, ads (Firebase, Crashlytics,
Sentry, ACRA…), WebView, dynamic code loading, `Runtime.exec`, APK download/installation,
external-storage or clipboard access, hard-coded secrets.

**Updates**: the checker only shows a dialog and opens the GitHub download page in the browser; it only
accepts links under `https://github.com/Inobody92/sillon/`. Android itself refuses an update signed
with a different key.

**Actions on the NAS**:

- Audio Station: read the library, rate songs, create, modify and delete playlists (delete only
  from the delete dialog). "Liked" and "hidden" songs are stored as playlists.
- File Station: logs in a second session with your password and reads/writes **one fixed file**,
  `/home/.sillon/profil.json`, in your home folder. No other paths, no delete or move.

## 3. Findings

| # | Severity | Finding | Where (commit `e7b800a`) |
|---|---|---|---|
| F1 | **Medium–High** | **Any app on the phone can connect to the playback service and read your DSM session id.** The service is exported (needed for Android Auto), and `onConnect` accepts every caller without checking its package or signature. Library items carry cover URLs that include `_sid=<session id>` and the NAS address. A malicious app could reuse that session against your NAS (Audio Station, possibly other APIs) while it is valid. It could also control playback and toggle likes. | `PlaybackService.kt:443,466-477`; `LibraryTree.kt:174,179`; `MediaItems.kt:70`; `SynoClient.kt:507` |
| F2 | Low | Callers of the same service can queue arbitrary URLs, which the app then fetches with its NAS HTTP client. No session id is added. With a pinned self-signed certificate such requests fail. | `PlaybackService.kt:605-610,105-126` |
| F3 | Low | The 2FA trusted-device token (`device_id`) and the certificate pin are stored unencrypted. The password, session and download-server token are encrypted with an Android Keystore key. On a rooted or compromised phone the device token lets a password holder skip 2FA. | `SecureStore.kt:23-29` |
| F4 | Low | The file extension of a song comes from its NAS path and is not sanitised when naming offline files. A hostile NAS could overwrite files inside the app's own private storage. It cannot reach other apps. | `OfflineStore.kt:90`; `Downloads.kt:136`; `SynoClient.kt:493` |
| F5 | Low | The widget loads covers with Media3's default loader. That loader doesn't use the pin, so covers fail on a self-signed NAS, and it receives the session-id URLs from F1. | `WidgetUpdater.kt:28,79` |
| F6 | Info | The password is held in memory for the whole session and sent again for the File Station login. It always goes over the pinned or system-trusted connection. | `SynoClient.kt:572-573` |
| F7 | Info | Exception messages are logged with `Log.w`. I didn't prove that none can contain a URL with `_sid`. Logs are readable only via adb or by the app itself. | `NasProfile.kt:64,80`; `TasteStore.kt:63,106` |

Good practices observed:

- HTTPS only.
- For a self-signed NAS, the certificate's SHA-256 fingerprint is shown for you to confirm, then only
  that certificate is accepted. If it changes, the connection is refused.
- Login is a POST, so the password is not in URLs.
- Backups are disabled.
- PendingIntents are immutable.
- No deep links and no content providers.
- The persisted queue and cache keys don't contain the session id.

## 4. Build and supply chain

| Item | Result |
|---|---|
| Repositories | `google()`, `mavenCentral()`, `gradlePluginPortal()` only; project repos forbidden (`FAIL_ON_PROJECT_REPOS`) |
| Dependencies | Mainstream, exact versions: AndroidX (Compose, Media3 1.8.0, WorkManager, Glance), OkHttp 4.12.0, Coil 3.3.0, kotlinx-coroutines, `sh.calvin.reorderable` 3.0.0 (drag-and-drop) |
| Gradle wrapper jar | SHA-256 matches Gradle's official checksum for 8.14.2 |
| CI | Release only on tag push; `contents: write`; no `pull_request_target`; signing key from GitHub Secrets, deleted after the job |
| History | 47 commits; no keystore, binary or secret ever committed (only the official wrapper jar) |
| Weak points | Actions pinned by mutable tag (`@v4`), not by SHA. Commits and tags are unsigned. The signing fingerprint is not published in the README or release notes. Two git identities appear in the history (likely the same person). |

## 5. Residual trust (not covered by this audit)

- **The developer's GitHub account and signing key.** Whoever controls them can publish a malicious
  update.
- **Future versions.** This audit covers v1.7.0 only, and the project ships several releases a week.
- **Dependencies.** Not checked for known vulnerabilities (no CVE scan).
- **Runtime behaviour.** Nothing was executed.

## 6. Recommendations if you install it

1. **Use a dedicated DSM account.** Make it a non-admin user with only Audio Station rights, and
   File Station limited to its home folder, or none if you don't need profile sync. This bounds the
   damage of F1 or of a bad update, whatever the findings.
2. Verify the download before installing:
   `sha256sum Sillon-1.7.0.apk` should be `eadb8113…3eb517d8`, and
   `apksigner verify --print-certs Sillon-1.7.0.apk` should show certificate SHA-256 `76f1412c…3d702a54`.
3. Be careful about other apps installed on the same phone (F1).
4. Review the changes, or at least the diff, before accepting future updates. Android guarantees only
   that they come from the same signing key.
5. Optional, strongest: build the APK yourself from commit `e7b800a` instead of using the release
   binary. This runs the project's Gradle build on your machine.
