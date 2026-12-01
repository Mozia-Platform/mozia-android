<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/assets/mozia-wordmark-panel.png">
    <img src=".github/assets/mozia-wordmark.png" alt="Mozia" width="320">
  </picture>
</p>

<p align="center">
  <strong>Your Backend. Your Database. Your Hosting.</strong>
</p>

<p align="center">The Kotlin client for Mozia — coroutines, OkHttp and Gson.</p>

---

Mozia Kotlin SDK for Android — a thin client for the Mozia Core API (minimum compatible
Mozia Core 1.2.0; 1.1.0 is qualified against Core 1.2.0): app-user auth, records, files and
realtime record subscriptions.

## Installation

### Maven Central

```kotlin
dependencies {
    implementation("io.github.mozia-platform:mozia-android:1.1.0")
}
```

`group`, `artifactId` and `version` are set in `gradle.properties` (`mozia.publish.*`).

### From source

Build the AAR, sources and javadoc into a file repository inside this checkout (JDK 17):

```bash
./gradlew publishReleasePublicationToBuildLocalRepository
# -> build/repo/io/github/mozia-platform/mozia-android/1.1.0/
```

and point a consuming project at it:

```kotlin
// settings.gradle.kts of the app
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("/path/to/mozia-android/build/repo") }
    }
}
```

Your app needs `<uses-permission android:name="android.permission.INTERNET" />`; the library
does not declare it. Transitive dependencies: Gson 2.10.1 (`api`), OkHttp 4.12.0 and
kotlinx-coroutines-android 1.7.3 (runtime), Kotlin stdlib 1.9.20.

### R8 / ProGuard

The AAR ships consumer rules (`consumer-rules.pro`) that keep what Gson needs: the generic
signatures of the SDK's `TypeToken` subclasses and the fields of its model classes. A minified
app needs nothing extra; `sample/` is built with `minifyEnabled true` and only those rules.

## Quick start

```kotlin
import io.mozia.sdk.*

val mozia = Mozia(MoziaConfig(
    serverURL = "https://your-mozia-server.com",
    appKey = "your-public-client-key",
))

// In a coroutine, e.g. lifecycleScope.launch { ... }
val auth = mozia.auth.signup(appId, SignupParams(
    name = "Ada", email = "ada@example.com",
    password = "Password123!", passwordConfirmation = "Password123!",
))
val client = mozia.withSession(auth.data.sessionToken)

// Records (ids are Long: Core ids are bigint)
val created = client.records.create(appId, collectionId, mapOf("title" to "Hello"))
val page = client.records.query(appId, collectionId, QueryParams(
    where = mapOf("status" to "active"), order = "-created_at", limit = 10, includeTotal = false,
))
client.records.patch(appId, collectionId, created.data.id, mapOf("status" to "archived"))
val next = page.meta?.nextCursor   // pass back as QueryParams(cursor = next)

// Files: upload streams from disk; anything over 50 MiB is refused before sending
val file = client.files.upload(appId, java.io.File(path))
val bytes = client.files.downloadBytes(appId, file.data.id)
```

## Errors

Every failure is a `MoziaError` with `status`, `code`, `message`, `errors` (validation messages
per field) and `retryAfter` (seconds, when the server sends `Retry-After`). Server refusals carry
Core's code (`VALIDATION_ERROR`, `UNAUTHENTICATED`, `FORBIDDEN`, `NOT_FOUND`, `RATE_LIMIT`,
`PAYLOAD_TOO_LARGE`, `REALTIME_UNAVAILABLE`, ...); a 500 can come without a code. Failures raised
on the device have `status == 0`: `NETWORK_ERROR` (see `cause`), `CLIENT_UNSUPPORTED`,
`PAYLOAD_TOO_LARGE` (pre-upload check), `INVALID_RESPONSE`, and the realtime codes below. A
malformed or HTML error body never crashes the client.

## Realtime (Beta)

Record subscriptions use Core's Reverb server (Pusher protocol 7) over OkHttp's WebSocket.
The Reverb key, host, port and scheme must be given; there are no defaults:

```kotlin
val mozia = Mozia(MoziaConfig(
    serverURL = "https://api.example.com",
    appKey = "your-public-client-key",
    realtime = RealtimeConfig(key = "<REVERB_APP_KEY>", host = "ws.example.com", port = 443, useTLS = true),
)).withSession(sessionToken)

val subscription = mozia.livequery.subscribe(appId, "posts", where = mapOf("status" to "published"),
    listener = object : LiveQueryListener {
        override fun onReady() { /* joined; called again after every recovery */ }
        override fun onEvent(event: LiveQueryEvent) { /* CREATED, UPDATED, DELETED, REMOVED */ }
        override fun onError(error: MoziaError) { /* final if subscription.state == CLOSED */ }
    })
// later
subscription.unsubscribe()   // or subscription.cancel() where you cannot suspend
```

`subscribe` returns once the channel is joined, or throws: `REALTIME_NOT_CONFIGURED`,
`REALTIME_UNAVAILABLE` (503), `FORBIDDEN` (403), `NOT_FOUND` (404, also for a collection the user
may not read), `REALTIME_TRANSPORT_UNAVAILABLE` (the socket cannot be reached). Afterwards the
subscription sends a heartbeat every 60 s, answers and sends `pusher:ping`, and reconnects with
exponential backoff, registering again under the new socket id. Delivery is best effort and at
most once: events published while disconnected are not replayed. Each subscription has its own
WebSocket. Callbacks run on a background thread.

## Push, Cloud Functions, installations: not available

`push.send`, `push.register` and `functions.invoke` are deprecated and **always** throw
`MoziaError` `CLIENT_UNSUPPORTED` without sending a request. In Mozia Core 1.0 and 1.1 these routes
require a server key or a dashboard session — and push answers 501, cloud code 503 even then —
and a server key must never ship in an app. Call them from your own backend.

## Device installations (self-service) — Unreleased, requires Core 1.3.0

> **Not in the published 1.1.0 release.** The `mozia.installations` API and
> `MoziaPushTokenManager` below are additive, unreleased work that depends on **Mozia Core
> 1.3.0**'s self-install endpoints. Against 1.1.0 they are not usable. Do not assume they exist
> on a 1.1.x server.

Unlike the privileged `push` API, a signed-in app user can manage **their own device's**
installation with the ordinary public app key plus their session — no server key. The owner is
taken from the session; there is no `appUserId` parameter and the SDK never sends one. Core
returns only a **masked** token suffix (`deviceTokenSuffix`), never the raw token.

```kotlin
val mozia = Mozia(config).withSession(sessionToken)

// Register this device (POST /me/installation)
val installation = mozia.installations.register(appId = 1, deviceToken = fcmToken, pushType = "fcm")

// Rotate the token in place (PATCH, device_token only)
mozia.installations.updateToken(appId = 1, deviceToken = newFcmToken)

// Update metadata only (PATCH, subset)
mozia.installations.updateMetadata(appId = 1, appVersion = "1.4.0", locale = "en")

// Remove this device (DELETE /me/installation)
mozia.installations.remove(appId = 1)
```

Local refusals (status 0, no request sent): `UNAUTHENTICATED` when there is no session,
`INVALID_ARGUMENT` for an empty `deviceToken` or an empty metadata update. Reclaiming a token
owned by a different logged-in user needs that user to `remove()` first, so a collision surfaces
as a 409 `INSTALLATION_OWNERSHIP_CONFLICT` (register) or `INSTALLATION_TOKEN_CONFLICT` (rotation).

### Token lifecycle: `MoziaPushTokenManager`

`MoziaPushTokenManager` coordinates the asynchronous FCM token and the asynchronous session for
you: it registers on login, rotates in place on refresh, re-registers on account switch, and
removes on logout. Concurrent refreshes are coalesced (register-then-rotate, never two
registrations), a late callback from a previous session is discarded, and `remove()` awaits the
in-flight sync before deleting. It runs on **your** `CoroutineScope` (never `GlobalScope`), exposes
a `StateFlow<State>` that carries only the masked suffix, and never logs raw tokens.

```kotlin
val manager = MoziaPushTokenManager(
    scope = myCoroutineScope,
    gateway = MoziaInstallationGateway(config, appId = 1, pushType = "fcm"),
)

// Observe (optional)
myCoroutineScope.launch { manager.state.collect { render(it) } }

// Session lifecycle
manager.onSession(sessionToken)   // login / account switch
manager.onTokenRefresh(fcmToken)  // first token or a refresh
manager.remove()                  // logout: awaits in-flight sync, then DELETE
manager.close()                   // explicit cleanup; does not touch your scope
```

### Native boundary — you own Firebase

The SDK does **not** initialise Firebase, request permissions, register a
`FirebaseMessagingService`, touch the manifest, add `google-services`, create notification
channels, display notifications, or add a Firebase dependency. Your app owns all of that and
simply hands the SDK the token it already has. Typical wiring:

```kotlin
// 1) After the user signs in, feed the current FCM token to the manager.
FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
    manager.onTokenRefresh(token)
}
manager.onSession(sessionToken)

// 2) Forward provider refreshes (a token can arrive before OR after auth; the manager
//    only acts once both a session and a token are known).
class AppMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) { manager.onTokenRefresh(token) }
}

// 3) On logout: manager.remove(). On account switch: manager.onSession(newSessionToken).
```

The Android 13+ runtime **notification permission** (`POST_NOTIFICATIONS`) is a separate concern
from backend device registration: your app requests it from the OS so notifications can be
*displayed*; registering the installation here only tells the backend where to *send* them. Do
both.

## Key safety

`appKey` in a client application must be a **public** key type — `javascript_key`,
`client_key` or `dotnet_key`. Never ship a secret key (`rest_api_key`, `master_key`,
`webhook_key`, `file_key`): a key compiled into an app can be read from it, and secret keys
carry write access to every record in the app.

A public key reads (and subscribes to) only collections opened to public keys; nothing is open
by default, and a collection without `public_key_permissions.read` answers 404. **Record writes
and file uploads require an app-user session** — sign the user in and use `withSession(...)` —
on collections with `app_user_permissions`. The record ACL applies on top: `MoziaRecord.isOwner`
tells a user whether they created a record, and only the owner may change its `acl` (which Core
returns to the owner only).

A caller that may write a record but not read it (a write-only ACL grant or an "inbox"
collection) gets a receipt from `create`/`update`/`patch` with Core 1.1.2: `record.readable` is
`false`, `data` is empty and `acl`/`isOwner`/`createdBy` are null. That does not mean the record
is empty; keep what you sent. A record whose keys are exactly `"0"`, `"1"`, ... can arrive from
Core as a JSON list; the SDK decodes it back to that index-keyed map.

If your app decodes `MoziaRecord` JSON with its own Gson (for example records it cached as JSON
with 1.0.x), decode through the SDK's records API instead, or treat a missing `readable` as `true`:
Gson does not run Kotlin default values, so a plain `Gson().fromJson` of JSON without the flag
yields `readable == false`, and an absent `data` stays `null`.

Grant access with `mozia collections permissions --app <id> --collection <id> --public-read`
(or `--app-user create,read`), or a `PUT /api/apps/{app}/collections/{id}` using a server-side key.

## API

- **Auth**: `signup`, `login`, `logout`, `me`, `withSession`
- **Records**: `query`, `get`, `create`, `update`, `patch`, `delete`
- **Files**: `list`, `upload`, `uploadBytes`, `downloadBytes`, `delete`, `getUrl` (deprecated)
- **LiveQuery**: `subscribe` → `LiveQuerySubscription` (`unsubscribe`, `cancel`, `state`)
- **Push / Functions**: deprecated, refused locally (see above)
- **Installations** (Unreleased, Core 1.3.0): `register`, `updateToken`, `updateMetadata`, `remove`; `MoziaPushTokenManager` for the token lifecycle

## Requirements

- Android minSdk 24 (compileSdk 34)
- Kotlin 1.9+, Kotlin Coroutines
- Mozia Core 1.0.0 or later (qualified against 1.1.0)

## Development

```bash
./gradlew :testDebugUnitTest       # unit tests (MockWebServer), JDK 17
./gradlew :sample:assembleRelease  # minified sample app (R8), see sample/README.md
```

The live suite (`src/test/java/io/mozia/sdk/live`) runs against a disposable Core with
`./gradlew :testDebugUnitTest -Pmozia.live=true`; its header lists the environment it needs.
CircleCI runs it only in the manual `live` workflow (a pipeline with `run_live=true`, then an
approval), against a Core v1.1.0 started inside the job; `ci/live/provision.mjs` creates the two
apps it needs.

## Releasing (maintainers)

Maven Central releases are uploaded by hand in the Central Portal. `./gradlew centralBundle`
builds the upload zip (`build/central/`). It signs through the local gpg agent with
`-Psigning.gnupg.keyName=<key id>` (unlock the key in a terminal first; the private key and its
passphrase never pass through Gradle), or with `ORG_GRADLE_PROJECT_signingKey` /
`signingPassword` for automation. It refuses to run without a signing key and without
`-Pmozia.publish.confirmNamespace=<group>` matching the verified namespace. Nothing in this
build uploads anything or reads a Central credential.

## License

Apache License 2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE).
