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

> **Availability.** **No published artifact.** Nothing exists under `io.mozia`.

Mozia Kotlin SDK for Android — a thin wrapper around the Mozia MBaaS API.

## Installation

Add to your app's `build.gradle.kts`:

```kotlin
dependencies {
    implementation("io.mozia:android:0.1.0")  // or use local project
}
```

For local development, include the project:

```kotlin
implementation(project(":mozia-android"))
```

## Quick Start

```kotlin
import io.mozia.sdk.*
import kotlinx.coroutines.*

val mozia = Mozia(MoziaConfig(
    serverURL = "https://your-mozia-server.com",
    appKey = "your-app-key"
))

// Auth
GlobalScope.launch {
    val auth = mozia.auth.login(1, LoginParams(email = "user@example.com", password = "secret"))
    val client = mozia.withSession(auth.data.sessionToken)

    // Records
    val records = client.records.query(1, 1, QueryParams(where = mapOf("status" to "active"), limit = 10, includeTotal = false))
    client.records.create(1, 1, mapOf("title" to "Hello"))
    client.records.patch(1, 1, 1, mapOf("status" to "archived"))

    // Files
    client.files.upload(1, java.io.File("path/to/photo.jpg"), "photo.jpg")
    val downloaded = client.files.downloadBytes(1, fileId)

    // Push
    client.push.send(1, PushPayload(title = "Hi", body = "Hello!"))
    client.push.register(1, deviceToken = "fcm-token", deviceType = "android")

    // Cloud Functions
    client.functions.invoke(1, "myFunction", mapOf("foo" to "bar"))

    // LiveQuery (REST subscribe/unsubscribe)
    val unsubscribe = mozia.livequery.subscribe(1, "posts", where = mapOf("status" to "published"), order = "-createdAt")
    // later: unsubscribe()
}
```

## Key safety

`appKey` in a client application must be a **public** key type — `javascript_key`,
`client_key` or `dotnet_key`. Never ship a secret key (`rest_api_key`, `master_key`,
`webhook_key`, `file_key`): a key compiled into an app or served in a bundle can be read
from it, and secret keys carry write access to every record in the app.

A public key authorizes analytics and payment intents, and reads plus realtime subscriptions
**only on collections that have been opened to public keys**. It can also list the collections it
is allowed to see. Nothing is open by default: a collection that has not been
granted `public_key_permissions.read` answers 404, the same answer it gives for a collection that
does not exist.

**Record writes and file uploads require an app-user session token** — sign the user in, then use
the session client — and those collections need `app_user_permissions` too. The server applies the
record ACL on top of both.

Grant access with `mozia collections permissions --app <id> --collection <id> --public-read`
(or `--app-user create,read`), or a `PUT /api/apps/{app}/collections/{id}` using a server-side key.

## API

- **Auth**: `signup`, `login`, `logout`, `me`, `withSession`
- **Records**: `query`, `get`, `create`, `update`, `patch`, `delete`
- **Files**: `list`, `upload`, `uploadBytes`, `downloadBytes`, `getUrl` (deprecated), `delete`

Mobile file operations require an authenticated app-user client created with `withSession(...)`. Public client keys alone cannot list or access files. Trusted server-side keys retain capability-scoped app-wide access.
- **Push**: `send`, `register`
- **Functions**: `invoke`
- **LiveQuery**: `subscribe` (REST registration returns an opaque private channel; WebSocket events require a separately tested implementation)

## Requirements

- Android minSdk 24
- Kotlin 1.9+
- Kotlin Coroutines

## License

Apache 2.0
