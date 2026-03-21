# Mozia Android SDK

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

## API

- **Auth**: `signup`, `login`, `logout`, `me`, `withSession`
- **Records**: `query`, `get`, `create`, `update`, `patch`, `delete`
- **Files**: `list`, `upload`, `uploadBytes`, `getUrl`, `delete`
- **Push**: `send`, `register`
- **Functions**: `invoke`
- **LiveQuery**: `subscribe` (REST subscription; WebSocket events require custom implementation)

## Requirements

- Android minSdk 24
- Kotlin 1.9+
- Kotlin Coroutines

## License

Apache 2.0
