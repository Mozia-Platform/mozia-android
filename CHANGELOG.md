## 1.2.0

- Push notifications: self-install device APIs (session-scoped `me/installation`) + MoziaPushTokenManager (provider-agnostic token lifecycle; FCM/APNs). No Firebase dependency added to the SDK. Qualified against Core 1.3.0; emulator-api24 smoke passed (pass=13 fail=0).

> **Push notifications ship as BETA / experimental.** Real-device APNs/FCM delivery has not been
> independently verified. The emulator smoke exercises the SDK surface, not real FCM device delivery.
> `provider_accepted` means the provider accepted the request, not that the device received the
> notification; duplicate delivery is possible and there is no exactly-once guarantee. Push is not
> production-stable in this release.

# Changelog

All notable changes to the Mozia Android SDK are documented here. The library follows semantic
versioning: from 1.0.0, a breaking change bumps the **major** version.

## [Unreleased]

Additive push device-installation support. **Requires Mozia Core 1.3.0** (the `me/installation`
self-install endpoints); not usable against the published 1.1.0 server. No existing public API
changes, so nothing here breaks source or binary compatibility with 1.1.0.

### Added

- **`mozia.installations` (`InstallationsApi`)** — self-management of the caller's own device
  installation with the public app key plus the app-user session, **no server key**. Methods:
  - `register(appId, deviceToken, deviceType = "android", pushType?, appVersion?, locale?)` →
    `POST /api/apps/{app}/me/installation`.
  - `updateToken(appId, deviceToken)` → `PATCH …/me/installation` (sends only `device_token`).
  - `updateMetadata(appId, deviceType?, pushType?, appVersion?, locale?)` → `PATCH …/me/installation`
    (subset; rejects an empty update locally).
  - `remove(appId)` → `DELETE …/me/installation`.

  The owner comes from the session: there is no `appUserId` parameter and no `app_user_id` is ever
  sent. No session → `UNAUTHENTICATED` locally (no request); empty `deviceToken` → `INVALID_ARGUMENT`
  locally.
- **`MoziaInstallation`** — new response model (`InstallationResource`). Carries only the **masked**
  `deviceTokenSuffix`; the raw token is never returned by Core nor exposed by the model (its
  `toString()` cannot leak it). This is a NEW type, distinct from the legacy `Installation`, so no
  existing data-class constructor changes (ABI preserved). Also `InstallationEnvelope` and
  `InstallationRemovedResponse`.
- **`MoziaPushTokenManager`** — optional, provider-agnostic token lifecycle coordinator: registers
  on login, rotates in place on refresh, re-registers on account switch, removes on logout.
  Coalesces concurrent refreshes (register-then-rotate, never two registrations), bumps a session
  generation and discards a stale-generation result (a late callback never binds to a newer
  session; the already-issued server request is not cancelled), awaits the in-flight sync before a
  `remove()`, exposes a `StateFlow<State>` with only the masked suffix, never logs raw tokens, runs
  on a caller-owned `CoroutineScope` (no `GlobalScope`), and has explicit `close()` cleanup. Ships
  with the default `MoziaInstallationGateway` backed by `InstallationsApi`.
- **`MoziaError` codes** `INVALID_ARGUMENT`, `INSTALLATION_OWNERSHIP_CONFLICT`,
  `INSTALLATION_TOKEN_CONFLICT` (additive constants).

### Native boundary

The SDK does not initialise Firebase, request notification permission, register a
`FirebaseMessagingService`, modify the manifest, add `google-services`, create channels, display
notifications, add a Firebase dependency, or register background workers. The app supplies its FCM
token; the README documents developer-controlled integration examples only. No new dependency is
added.

## [1.1.0] - 2026-11-30

Release qualifying `mozia-android` against Mozia Core 1.2.0. **Minimum compatible Mozia Core: 1.1.2 (qualified against 1.2.0).**
Source-level fixes for the Core response shapes, pending runtime qualification (unit tests
written, not yet run in CI; no live run).

### 1.1.0 compatibility: residual binary breaks

Released as **1.1.0** (owner decision). Source that uses the SDK compiles unchanged, and code compiled
against 1.0.x that only decodes records, calls the APIs, or constructs `MoziaRecord` still links.
These still break and need a rebuild or a source change:

- **`MoziaRecord.copy(...)` / `copy$default`.** Both gain the `readable` parameter. Code compiled
  against 1.0.x that calls `copy` fails with `NoSuchMethodError` until it is recompiled; recompiled
  Kotlin source is unchanged.
- **Java source calling the 10-argument constructor.** The 1.0.x constructor is kept for compiled
  callers only (hidden, so `javac` does not resolve it). Java source must pass `readable` (`true`)
  when it is recompiled.
- **`component11()`** is new (`readable`); `component1()`..`component10()` are unchanged.

### Fixed

- **A write receipt no longer crashes the app.** Core 1.1.2 answers a create/update/patch by a
  caller that may write but not read the record with `{id, app_id, collection_id, readable:false,
  created_at, updated_at}` and no `data`. Gson left the non-null `MoziaRecord.data` null, and the
  first `record.data[...]` threw a NullPointerException. `data` is now `{}` when absent or null.
- **A record `data` sent as a JSON list no longer fails the call.** Core sends a map whose keys are
  exactly `0..n-1` as a list. A non-empty list threw `INVALID_RESPONSE`, failed a whole `query()`
  page for one such row and silently dropped the realtime event. A list now decodes as an
  index-keyed map (`["a","b"]` -> `{"0":"a","1":"b"}`); the same applies to the top level of `acl`
  and `included`, to each included entry's `data` (absent or null there becomes `{}`), and to
  `LiveQueryRecord.data`. Values nested inside `data` are not changed (a nested `[]` stays a list).
  A scalar `data`, which Core never sends, decodes as `{}`. This follows the SDK response contract for Core 1.1.2 (§4.2, §5).
- **A `null` `created_at`/`updated_at` no longer leaves a null in a non-null String.** Core may
  send `null` for rows imported without timestamps; `MoziaRecord.createdAt`/`updatedAt` are then
  `""` (documented fallback, contract §2.1). `LiveQueryRecord` timestamps were already nullable.

### Added

- **`MoziaRecord.readable`** (`Boolean`, default `true`): `false` on a Core 1.1.2 write receipt, so
  an app can tell a withheld body from an empty record. Only the JSON boolean `false` counts; an
  absent flag (every readable record) is `true`. It is a new last constructor parameter of the data
  class; the 1.0.x constructor is kept as a hidden constructor with the same parameters and
  defaults, so code compiled against 1.0.x that constructs a `MoziaRecord` still links.
- `MoziaError.CONFLICT` and `MoziaError.RELATION_DELETE_RESTRICTED`. A 409 whose body has no code,
  or an empty one, now reports `CONFLICT`. Other code-less refusals leave `code` null; an empty
  `code` string is no longer passed through.

### Changed

- **`MoziaRecord.equals`, `hashCode` and `toString` include `readable`.** A receipt is not equal to
  a readable record with the same identity and timestamps, and `toString` prints `readable=...`.
- **Apps that decode `MoziaRecord` with their own Gson** (for example records cached as JSON by a
  1.0.x app) get `readable = false` for JSON without the flag, because Gson does not run Kotlin
  default values. Decode through the SDK, or treat a missing `readable` as `true`.

## [1.0.0]

**First public release** on Maven Central, as `io.github.mozia-platform:mozia-android:1.0.0`
(namespace verified in the Central Portal). It works with Mozia
Core 1.0.0 and later and was qualified against Mozia Core **1.1.0** (tag `v1.1.0`): unit tests,
lint, the release AAR and a minified (R8) sample, the live suite against a disposable Core 1.1.0
with Reverb (11/11), and the minified sample on an Android 16 (API 36) emulator against that Core
(13/13). 0.2.0 was never published; its changes, listed below, ship in 1.0.0.

### Changed since 0.2.0

- Version 1.0.0; Maven group `io.github.mozia-platform` instead of the unapproved `io.mozia`.
  The Kotlin package stays `io.mozia.sdk`.
- `CLIENT_UNSUPPORTED` and deprecation messages no longer name a Core version (test updated
  first).
- `centralBundle` builds a signed Central Portal upload bundle locally, signing through the local
  gpg agent (or in-memory keys for automation); nothing uploads.

## [0.2.0] — never published (its changes ship in 1.0.0)

### Breaking

- **Signup sends the payload the server validates.** `SignupParams` changes from
  `(email?, username?, password, data?)` to `(name, email, password, passwordConfirmation,
  deviceInfo?)`; the old shape was rejected with 422 on every call. `LoginParams` becomes
  `(email, password, deviceInfo?)`.
- **Ids are `Long`.** Core ids are `bigint`; an `Int` id failed to decode past 2^31. Every id
  property (`MoziaRecord`, `File`, auth user/session/installation) and id parameter
  (`collectionId`, `recordId`, `fileId`) is `Long`, and `File.size` too.
- **Untyped JSON numbers keep their type.** Record `data` (and `acl`) decode integral numbers as
  `Long` and others as `Double`; before, every number was a `Double` (`1` read back as `1.0`, and a
  bigint past 2^53 was rounded). Record `data` is `Map<String, Any?>`.
- **Push, Cloud Functions and installations are refused locally.** `push.send`, `push.register`
  and `functions.invoke` are deprecated and throw `MoziaError` `CLIENT_UNSUPPORTED` (status 0)
  without a request: in Core 1.0 they need a server key, which must never ship in an app. Before,
  each call was a guaranteed 401.
- **Realtime is a WebSocket client and needs explicit settings.** `livequery.subscribe` takes a
  `LiveQueryListener` and returns a `LiveQuerySubscription` (invoking it still unsubscribes), and
  requires `MoziaConfig.realtime = RealtimeConfig(key, host, port, useTLS)`; without it the call
  fails with `REALTIME_NOT_CONFIGURED`.
- `QueryParams.where` is `Map<String, Any?>`; record writes take `Map<String, Any?>` and send
  `null` values.
- `File.path` is deprecated: Core never returns storage paths.

### Added

- Realtime over Core's Reverb server (Pusher protocol 7, OkHttp WebSocket; no new dependency):
  `socket_id` as `X-Connection-Id`, `/broadcasting/auth`, `pusher:subscribe`, decoded
  `record.created/updated/deleted/removed` events, heartbeat every 60 s, ping/pong, reconnect with
  exponential backoff and re-subscription, typed refusals, clean unsubscribe.
- `MoziaRecord.acl`, `isOwner`, `createdBy`, `appId`, `included`; `File.appUserId`, `updatedAt`.
- `MoziaError.retryAfter` (seconds, from `Retry-After`) and `cause`; device-side codes
  `NETWORK_ERROR`, `CLIENT_UNSUPPORTED`, `INVALID_RESPONSE`, `PAYLOAD_TOO_LARGE`, realtime codes.
- `files.upload` / `uploadBytes` take an optional `contentType`; it defaults to a guess from the
  file name.
- Optional `acl` on `records.create`, `records.update` and `records.patch` (`@JvmOverloads`).
- `files.downloadBytes`, which carries the app key and session.
- Consumer R8 rules for Gson and the SDK's models, shipped in the AAR.
- `LICENSE` and `NOTICE` inside the AAR (`META-INF/mozia-android/`), and a Maven publication with
  sources and javadoc jars and a full POM (to a build-local repository only).

### Fixed

- `"message": null` (or any null/odd-typed envelope field) in an error crashed the client with
  `UnsupportedOperationException`; every error now becomes a `MoziaError`, HTML bodies included.
- Query values (`cursor`, `order`, `cursorDirection`, `where`) are percent-encoded; a base64
  cursor containing `+` reached the server with a space and was refused.
- A refused download kept no envelope code; it now carries Core's code and message (and asks for
  JSON first, so Core sends the envelope rather than an HTML page).
- `files.upload(File)` read the whole file into memory; it streams it, and a file over 50 MiB is
  refused before any byte is sent.
- Responses are always closed, including 204 and error paths.

### Changed

- `MoziaConfig` documentation no longer describes `appKey` as the REST API key — a secret
  credential that would be readable from any shipped APK.

### Server requirement

Mozia Core 1.0.0 or later, qualified against 1.1.0 (collection permission model: reads reach
only the collections explicitly granted to the caller; nothing is granted by default).
