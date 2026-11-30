# Sillon: design of the session-leak fix (F1/F2)

Status: implemented, 2026-11-25, on branch `fix/cover-provider` of the fork `anderewrey/sillon`,
based on upstream `v1.7.0` (`e7b800a`). It builds, and the JVM unit tests pass locally and in CI.
**Nothing has been tested on a device.** Findings F1–F5 refer to
[security-audit-v1.7.0.md](security-audit-v1.7.0.md).

## 0. What was implemented

Decisions D1–D4 were taken as recommended in §11.

| Commit | Content |
|---|---|
| `3c541e3` | `CoverRequest`, `CoverSource`, `SessionGate`; `FakeDsm` serves `cover.cgi`; tests |
| `bd59679` | `CoverProvider` (exported, read-only), `CoverUris`; the 4 producers switched |
| `651d72c` | `resolve()` rebuilds other apps' items from `mediaId` (self = same UID) |
| `ae2aa17` | `CallerPolicy`: classifies and logs callers (tag `SillonAppelants`), rejects no one |
| `87aef00` | Unknown callers: player commands only, minus set/change media items; no session commands |
| `4efec31` | `device_id` encrypted with migration; `safeExtension()` |
| `cd1c404` | Provider fails fast: bounded waits (3 s), no NAS retry for 30 s after a network error |
| `2d253e9` | System UID and platform-signed callers count as trusted (Google's AAOS advice) |

Branch `observe/caller-log` points at `ae2aa17`: it logs callers without restricting anyone.

Differences from the design below:

- `restoreQueue` and `onPlaybackResumption` no longer open the NAS session in advance. They did it
  only to build cover URLs. The session now opens on first playback, or on the first cover
  request.
- Fail-fast after network errors and the platform-signature rule were not in the original design.
- `KnownCallers` covers only release keys. Android Auto and Wear come from UAMP. The Google app and
  Assistant on AAOS also match Google's Assistant documentation. The Android Auto simulator and
  Google's non-release keys are left out.

Still unverified, in addition to §13:

- Coil and Media3 loading `content://` on a device.
- The `device_id` migration (Keystore code, not covered by JVM tests).
- Offline album-key equality on real NAS tags (tested only with synthetic values).
- Session expiry against the real NAS. A non-200 reply, or error code 105, does not trigger a
  re-login.
- Caller classification on real devices. On Android 8.x, legacy controllers have no UID and fall
  to "unknown". The Gemini app's package name is not documented.

## 1. Principle

**Nothing that leaves the app may carry the DSM session id.** Audio already works this way:
songs are published as `sillon://song/<id>.<ext>?id=<id>`, and the `_sid` is added inside the
app when the player fetches them (`PlaybackService.kt:110-121`). Covers get the same
treatment through a `content://` provider, the format Android Auto documents for artwork.

Checking who connects comes second, as defence in depth. Without it, even legitimate callers
(Android Auto, the system UI, notification-listener apps) receive the `_sid` today.

## 2. Commits

One concern per commit, on branch `fix/cover-provider` of the fork. Each push builds a debug APK
in CI.

| # | Commit | Fixes | Risk |
|---|---|---|---|
| 1 | `CoverSource` (plain Kotlin) and `FakeDsm` cover support, with tests | none yet | none (no behaviour change) |
| 2 | `CoverProvider`, manifest entry, `CoverUris`; switch the 4 producers | F1 (leak), F5 | medium |
| 3 | `resolve()`: items from other apps are rebuilt from their `mediaId` | F2 | low |
| 4 | Caller policy in `onConnect`, in observe mode (log only) | none | none |
| 5 | Caller policy enforced | F1 (defence in depth), F2 | **high** |
| 6 | Encrypt `device_id`; sanitise the file extension | F3, F4 | low |

Commits 4 and 5 are split so that you can see which apps really connect on your phone and in
your car before anything is rejected.

## 3. Cover URIs

The authority is `<applicationId>.covers`, taken from `context.packageName` at runtime so that a
`-PappIdSuffix` build doesn't collide. In the manifest it's `${applicationId}.covers`.

```
content://<pkg>.covers/song?id=music_123&k=1a2b3c4d
content://<pkg>.covers/album?name=<album>&artist=<display artist>&k=1a2b3c4d
```

| Parameter | Meaning |
|---|---|
| `id` | Song id for `getsongcover` |
| `name`, `artist` | Album name and `displayArtist` for `getcover` (same values as `SynoClient.coverUrl`) |
| `k` | Offline cover key, `OfflineStore.coverKey(...)`, computed when the URI is built |

The URIs are stable (no session), so they also work as cache keys for Coil, the widget and
Media3's `CacheBitmapLoader`.

A new `OfflineStore.coverKey(album: Album)` must give the same key as `coverKey(song)` for the
songs of that album, i.e. `hash(album.name + "|" + album.albumArtist)`. For songs, `k` is
`coverKey(song)` exactly as today, so downloaded covers keep working with no network.

## 4. `CoverProvider`

Split in two:

- **`CoverSource`**: plain Kotlin, no Android types, so it's unit-testable without Robolectric.
  It takes a parsed `CoverRequest` (`Song(id, k)` / `Album(name, artist, k)`) and returns a
  `File` or null.
- **`CoverProvider : ContentProvider`**: a thin wrapper. It parses the `Uri` into a
  `CoverRequest`, calls `CoverSource`, and returns a read-only `ParcelFileDescriptor`. Any failure
  becomes `FileNotFoundException`, the contract of `openFile`.

Lookup order: offline cover (`filesDir/offline/covers/<k>.jpg`), then the provider's disk cache
(`cacheDir/covers/`), then the NAS through `SessionHolder` and `client.http`. The NAS fetch keeps
the certificate pinning and adds `_sid` internally. Its result is written to the cache.

Requirements:

1. **Cold start.** There is no `Application` class, and the provider can be the first component
   created. It calls `OfflineStore.init(context)` itself and restores the session with
   `SessionHolder.restore` when needed.
2. **No login storm.** Android Auto may request a whole grid of covers at once.
   `SessionHolder.restore()` and `refreshSession()` have no single-flight and no memory of
   failures, and repeated failed logins can trigger DSM's auto-block.
   - Allow one restore or re-login at a time, and back off after a failure (e.g. 60 s with no
     further attempt).
   - Re-login only when the reply is a parsed session error (106, 107, 119). Any other non-image
     reply is a plain failure.
3. **Binder threads.** `openFile` blocks a binder thread from a pool the media service also uses.
   - Use a short timeout for cover fetches (e.g. 10 s total), with a per-call clone of
     `client.http`.
   - Cap concurrent NAS fetches (e.g. 4).
   - De-duplicate in-flight requests per cover. Every song of an album shares one URI.
4. **File safety.**
   - No URI value becomes a file name. Cache names are the SHA-256 of the normalised request.
   - `k` is used only if it matches `^[0-9a-f]{1,8}$`, the format `Integer.toHexString` produces.
   - Mode must be `r`. Cap the body size (e.g. 5 MB). Write to a temp file and rename it.
5. **Only images.** Accept a reply only if `Content-Type` starts with `image/`, as
   `Downloads.fetchCover` already does. Trim the cache to a size cap (e.g. 50 MB, oldest first).
6. **Other methods.** `query`/`insert`/`update`/`delete` return null or 0. `getType` returns
   `image/*`, or sniffs the magic bytes.

**Unverified DSM behaviour:** what `cover.cgi` returns for an expired `_sid` (JSON error code?
HTTP status?) is not known. The design handles anything that isn't an image generically, and
re-logs in only on a parsed 106/107/119. Tests against `FakeDsm` prove our logic, not DSM's
behaviour. Capture this on the real NAS.

## 5. Producers to switch

The places that put a cover into published `MediaItem`s:

| Where | Today | After |
|---|---|---|
| `LibraryTree.kt:174` `songItem` | album `coverUrl(withSid)` ?: `songCoverUrl(withSid)` | `CoverUris.album(album)` ?: `CoverUris.song(song)` |
| `LibraryTree.kt:179` `albumItem` | `coverUrl(withSid)` | `CoverUris.album(album)` |
| `PlayerController.kt:90-93` `itemsFor` | offline `file://` ?: album URL ?: song URL | `CoverUris.album` ?: `CoverUris.song` (the provider looks offline first) |
| `MediaItems.kt:68-70` `artwork` (also used by `PlaybackService.buildItems`) | offline `file://` ?: `songCoverUrl(withSid)` | `CoverUris.song(song)` |

Side benefit: building a cover URI no longer needs a session. `restoreQueue` no longer has to
wait up to 4 s for the NAS just to get covers.

Not changed: the 7 in-app screens that load covers directly with `withSid = true` (Home, Albums,
Album detail, Search, Playlist detail). They stay inside the app. `Downloads.fetchCover` is also
unchanged.

`OfflineStore.coverUri` (`file://`) becomes unused and can be removed.

## 6. Consumers (their behaviour changes)

| Consumer | Effect |
|---|---|
| Media notification and lock screen | The default `CacheBitmapLoader(DataSourceBitmapLoader)` resolves `content://` through `DefaultDataSource`. Covers now go through the pinned client, so they should start working on a self-signed NAS. |
| Widget (`WidgetUpdater`) | Same loader, so F5 is fixed. `coverKey` becomes stable; the sid-stripping comment goes. |
| In-app player, queue, turntable | Coil 3 loads `content://` natively. `SynoClient.stableKey` returns non-HTTP URIs unchanged. |
| Android Auto | Gets `content://` covers, the documented format. |

## 7. `resolve()` (F2)

Today an item that has a `localConfiguration` is passed through unchanged, with its URI and
metadata (`PlaybackService.kt:608-610`).

After the change:

- **Our own app** (`controller.uid == Process.myUid()`): unchanged. `PlayerController` already
  builds correct `sillon://` items.
- **Any other app:** ignore the URI and metadata and rebuild from `mediaId` through the existing
  path (`tree.expand(id) ?: tree.item(id)`). Android Auto sends ids only, so it isn't affected.
  Voice queries keep going through `playbackForQuery`.

`resolve()` gets the `ControllerInfo` from `onAddMediaItems` / `onSetMediaItems`.

## 8. Caller policy (`onConnect`)

**Decide by UID, never by package name.** In Media3 1.8.0, a `MediaController`'s package name
is self-declared in the connection bundle. `MediaSessionStub.connect` takes `request.packageName`
from it and showed no check against the Binder UID. `isMediaNotificationController`,
`isAutoCompanionController` and `isAutomotiveController` are plain package-name comparisons; the
last two are documented as "not a security validation".

Policy:

| Caller | Decision |
|---|---|
| `controller.uid == Process.myUid()` (our app, Media3 notification controller) | Accept with all commands. Never reject: the docs warn the app breaks. |
| `controller.isTrusted` (system, `MEDIA_CONTENT_CONTROL`, enabled notification listener) | Accept with all commands |
| UID whose packages (`packageManager.getPackagesForUid(uid)`) include an allow-listed package **and** whose signing certificate matches (Android Auto, Google Assistant / Gemini, Wear OS) | Accept with all commands |
| Anyone else | **Decision D2** (§11) |

Notes:

- `isTrusted` comes from the platform's `isTrustedForMediaControl`. Whether it validates the
  claimed package against the UID wasn't verified. With the root fix in place, a trusted caller
  gets no secret anyway.
- On Android 8.0/8.1 (minSdk 26), legacy controllers have a negative UID. They can only be treated
  as unknown, which could break old-Android Auto setups. Decision D2 covers this.
- Commit 4 logs every connection (package, UID, decision) without rejecting anyone. Commit 5
  enforces, after you've driven with Android Auto and used the watch with commit 4 installed.

## 9. Minor fixes (commit 6)

- **F3:** `SecureStore` saves `device_id` encrypted. On load: decrypt, and if that fails, read it
  as legacy plaintext and re-save it encrypted. Without this migration, every user would face
  2FA again. The certificate fingerprint is public and stays as is.
- **F4:** a single `safeExt(song.ext)` returns the extension if it matches `^[A-Za-z0-9]{1,5}$`,
  else `bin`. It's used by `OfflineStore.fileFor` and `Downloads.kt:136`.

## 10. Tests

No Robolectric (`isReturnDefaultValues` stubs `Uri`), so everything testable lives in plain Kotlin:

- **`FakeDsm`** gets a GET branch for `/webapi/AudioStation/cover.cgi`:
  - Returns `image/jpeg` bytes when `_sid` matches the current session.
  - Returns JSON error 119 while `expireSessionTimes > 0`.
  - Returns a JSON non-session error for an unknown id.
- **`CoverSourceTest`:**
  - The offline cover wins and needs no network. The key must equal `coverKey(song)`, as in
    `OfflineStoreTest`.
  - Cache hit.
  - NAS fetch with `_sid`.
  - Expired session: exactly one re-login, even with 20 concurrent requests.
  - Failed re-login: back-off, no second attempt.
  - A JSON reply is never written to the cache.
  - An invalid `k` or oversized body is rejected.
- **`CoverRequest` parsing** from path and query strings: unknown path, missing parameters,
  hostile `k`.
- **`safeExt`** and the `device_id` migration (the crypto part needs a device, so test only the
  fallback logic).

`onConnect` and `resolve()` need a device: see §12.

## 11. Decisions for you

| # | Question | Options | My recommendation |
|---|---|---|---|
| D1 | Provider access | (a) `exported="true"`, read-only, like Google's UAMP sample. (b) `exported="false"` with `grantUriPermissions` and a prefix grant to each accepted caller in `onConnect`. | (a). It exposes only cover images and is what Google's sample does. The cost: any app can make Sillon fetch covers by arbitrary id or album name, which reveals what's in your library. (b) is stricter but might break Android Auto if its images are loaded by another package than the one that connects. Unverified. |
| D2 | Unknown callers | (a) Reject. (b) Accept with playback commands only: no browsing, no adding items, no like. | (b) at first. Once the root fix is in, browsing leaks nothing, and (b) can't break an unexpected legitimate caller. Move to (a) after observing real connections. |
| D3 | Allow-list of certificates | (a) Write a small validator with the certificate hashes for Android Auto, Assistant and Wear. (b) Copy UAMP's `PackageValidator` and its XML (Apache-2.0 into an MIT project: keep the licence header and add a NOTICE). | (a) if D2 = (b), since the list only matters for full access. Otherwise (b). |
| D4 | Robolectric (new test dependency) | Add it or not | No, for now. The plain-Kotlin split covers the logic. |

## 12. Manual device checklist (per APK)

Nothing below has been run yet.

- [ ] In-app: album grid, player screen, queue, turntable colours show covers.
- [ ] Offline: download an album, enable flight mode, play it. Covers in the app, notification,
      lock screen and widget.
- [ ] Notification and lock screen covers (also on a self-signed NAS, where they likely fail
      today).
- [ ] Widget covers, and covers after a NAS reconnection.
- [ ] Bluetooth headset play/pause/next.
- [ ] "Resume" card after the app is killed (Android 11+).
- [ ] Android Auto, on a car or the desktop head unit: browse albums with covers, play from an
      album, voice search.
- [ ] Wear OS controls, if you have a watch.
- [ ] Commit 4 log: list which packages and UIDs connect in each scenario above.
- [ ] Session expiry: log out from DSM (or wait), then browse in Android Auto. Covers come back
      after exactly one re-login.

## 13. Not verified

- What `cover.cgi` returns for an expired session (§4).
- Whether Android Auto loads artwork from the same UID that connects (matters for D1 (b)).
- Whether the platform's `isTrustedForMediaControl` validates the package against the UID.
- The legacy `MediaBrowser` path's package and UID source on API ≥ 28. Believed to come from the
  framework, not checked.
- Line numbers refer to `e7b800a`.
