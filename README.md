<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/banner-dark.png" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/banner-light.png" />
  <img alt="okcronet" src="docs/assets/banner-light.png" width="100%" />
</picture>

# okcronet

[中文](README_CN.md) · [Maven Central](https://central.sonatype.com/artifact/io.github.limuyang2/okcronet/2.1.0) · [2.1.0 release notes](https://github.com/limuyang2/okcronet/releases/tag/2.1.0)

okcronet is an Android HTTP client built on Cronet. It combines an OkHttp-style request and interceptor API with Cronet's HTTP/3 and QUIC support.

okcronet manages calls, headers and timeouts directly so interceptors can control the full request lifecycle. For background on the design, see the [Cronet transport for OkHttp](https://github.com/google/cronet-transport-for-okhttp/) and the [OkHttp QUIC discussion](https://github.com/square/okhttp/issues/907).

## What's new in 2.1.0

- Use [Kotlin coroutines](#kotlin-coroutines) to await a response, read a successful body, or process a response in a block that closes it automatically.
- Subscribe to [server-sent events](#server-sent-events) with Kotlin Flow or Java callbacks. [Automatic reconnection](#reconnection-and-resumption) is opt-in and limited to GET requests without a body.
- Read [lines or byte chunks](#line-and-byte-streams) as they arrive, [cancel calls by tag](#cancel-by-tag), and enable [HTTP logging](#http-logging) with sensitive headers masked by default.

# Installation

Add `mavenCentral()` and `google()` to your repositories. Include okcronet and choose one of the Cronet setups below.

## Core library

```kotlin
implementation("io.github.limuyang2:okcronet:2.1.0")
```

> **Upgrading from 2.0.x?** Remove `io.github.limuyang2:okcronet-coroutines` to avoid duplicate classes. The core library now includes the coroutine extensions. Replace `call.executeAsync()` with `call.awaitResponse()` and import `okcronet.coroutines.awaitResponse`. The old method remains available as a deprecated alias.

The 2.1.0 core library uses the Kotlin 2.5.0 toolchain and emits Kotlin 2.3 metadata and JVM 1.8 bytecode. Standalone Android consumers compiled with Kotlin Gradle plugin versions 2.2.10, 2.3.20, 2.4.21 and 2.5.0. Okio and kotlinx-coroutines-core are transitive API dependencies. See the [tested configurations](docs/2.1.0-streaming-plan.md#7-消费者兼容性).

## Cronet

### Bundled Cronet

#### Google Maven (recommended)
[Latest Version (MvnRepository)](https://mvnrepository.com/artifact/org.chromium.net/cronet) · [Google Maven Index](https://dl.google.com/dl/android/maven2/org/chromium/net/group-index.xml)
```kotlin
// Cronet core API (also enables Android 14+ system HttpEngine & fallback; replaces deprecated cronet-api / cronet-common)
implementation("org.chromium.net:cronet:500.1.0")
// Bundled native .so implementation (no Google Play Services required; replaces deprecated cronet-embedded)
implementation("org.chromium.net:cronet-bundled:500.1.0")
```
#### Chromium snapshots
If you want a snapshot built directly from `chromium`, you can obtain it from the official storage bucket: [Google Cloud Storage](https://console.cloud.google.com/storage/browser/chromium-cronet/android;tab=objects?inv=1&invt=Abmz0w&prefix=&forceOnObjectsSortingFiltering=true)

### Google Play Cronet
Reference link - [Android Developers](https://developer.android.com/develop/connectivity/cronet/start#kts)
```kotlin
implementation("org.chromium.net:cronet:500.1.0")
implementation("com.google.android.gms:play-services-cronet:18.1.1")
```

# Usage

## Create a shared CronetEngine

Create a [CronetEngine](https://developer.android.com/develop/connectivity/cronet) once and reuse it across requests. Pass it to `CronetClient.Builder`.

```kotlin
    private val cronetEngine: CronetEngine by lazy(LazyThreadSafetyMode.NONE) {
        val httpCacheDir =
            File(
                this.applicationContext.externalCacheDir ?: this.applicationContext.cacheDir,
                "http"
            )

        if (!httpCacheDir.exists()) {
            httpCacheDir.mkdir()
        }

        CronetEngine.Builder(this.applicationContext)
            .setStoragePath(httpCacheDir.absolutePath)
            .enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISK, 1048576)
            .enableHttp2(true)
            .enableQuic(true)
            .enableBrotli(true)
            .build()
    }
```

## Scheduling and timeouts

`enqueue()` runs up to 64 calls at once and 16 per original host. Set `Dispatcher.maxRequests` and `maxRequestsPerHost` on a dispatcher passed to `setDispatcher()` to customize these limits. Calls run in queue order, skipping hosts at capacity. The slot is released when the callback returns. `execute()` runs on the calling thread.

`setCallTimeoutMillis()` defaults to `0L` (unlimited). The earlier of this limit and a deadline set on `call.timeout()` covers queueing, cookies, redirects, upload and download through body EOF or close, including pauses. After `onResponse`, a timeout raises `CronetTimeoutException` during body reads.

`CronetClient.newBuilder()` copies the settings, interceptors and request annotations. Derived clients share the engine and, by default, the dispatcher, including its concurrency limits and `cancelAll()`. Use `setDispatcher()` or `setCallbackExecutorService()` for separate scheduling. An explicit dispatcher takes precedence.

In an interceptor, pass the request to the chain returned by `withReadTimeout()` or `withWriteTimeout()`. The override applies to that `proceed()` and its redirects. Zero disables the corresponding idle timeout. The call deadline still applies.

```kotlin
val client = CronetClient.Builder(cronetEngine).build()
val transferClient = client.newBuilder().addInterceptor { chain ->
    chain.withReadTimeout(15, TimeUnit.SECONDS)
        .withWriteTimeout(30, TimeUnit.SECONDS)
        .proceed(chain.request())
}.build()
```

## GET
```kotlin
    // Create CronetClient
    val cronetClient = CronetClient.Builder(cronetEngine).build()

    // Build Request
    val request = Request.Builder()
        .url("https://www.fastly.com/quic-http-3")
        .get()
        .build()

    // Initiate network requests synchronously
    cronetClient.newCall(request).execute().use { response ->
        println(response.body?.string())
    }

```

`response.header(name, defaultValue)` returns the last matching value or the default (`null` if omitted). `response.headers(name)` returns all matching values in order. Both lookups ignore case and use the cached `response.headers`.

## Kotlin coroutines

Use `awaitResponse()` to inspect any HTTP status and manage the response yourself. The [block overload](#managed-responses-and-http-errors) closes the response for you.

```kotlin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okcronet.CronetClient
import okcronet.coroutines.awaitResponse
import okcronet.http.Request

suspend fun fetch(client: CronetClient, request: Request): String? =
    client.newCall(request).awaitResponse().use { response ->
        withContext(Dispatchers.IO) { response.body?.string() }
    }
```

Each call executes once. `awaitResponse()` uses `enqueue()` and returns HTTP error responses too. Canceling the coroutine while waiting cancels the call and closes any undelivered body. A request timeout propagates as `CronetTimeoutException`. After return, the caller owns the response. Keep blocking reads on an I/O dispatcher and close the response with `use`.

### Managed responses and HTTP errors

`call.awaitResponse { response -> ... }` and `client.awaitResponse(request) { ... }` run a synchronous conversion on the IO dispatcher for any HTTP status. Consume the body inside the block. The library closes it on return, failure or cancellation. Canceling interrupts blocking reads.

```kotlin
import okcronet.CronetClient
import okcronet.HttpStatusException
import okcronet.coroutines.awaitResponse
import okcronet.coroutines.awaitString
import okcronet.http.Request

suspend fun readStatus(client: CronetClient, request: Request): Int =
    client.awaitResponse(request) { it.code }

suspend fun readText(client: CronetClient, request: Request): String {
    val input = request.newBuilder().errorBodyPreview(4096, 500).build()
    return try {
        client.newCall(input).awaitString()
    } catch (e: HttpStatusException) {
        println("HTTP ${e.code}, requestId=${e.requestId}, retryAfterMs=${e.retryAfterMillis}")
        throw e
    }
}
```

`awaitString()`, `awaitBytes()` and `awaitByteString()` read an entire successful body into memory. Use a new Call for each operation. The shortcuts, line and byte streams, and SSE throw `HttpStatusException` (a `ProtocolException`) for rejected HTTP statuses. It exposes `code`, `url`, `headers`, `requestId` (X-Request-ID) and `retryAfterMillis`. Error previews are off by default. The example captures up to 4096 bytes within 500 ms. Read the available ByteString prefix from `e.errorBodyPreview`.

`response.retryAfterMillis()` accepts seconds or an HTTP date. It returns zero for a past date and null for missing, duplicate or invalid values. `CronetTimeoutException.phase` reports `CALL`, `RESPONSE_HEADERS` (including cookie waits), `READ`, `WRITE`, `FIRST_EVENT`, `SSE_SESSION` or `UNKNOWN`.

## Server-sent events

Since 2.1.0 the core library supports GET subscriptions and streaming POST responses. Pass a Request with your method, body and headers. SSE disables caching and adds `Accept: text/event-stream` if absent.

```kotlin
import kotlinx.coroutines.flow.takeWhile
import okcronet.CronetClient
import okcronet.http.Request
import okcronet.sse.EventSourceOptions
import okcronet.sse.eventSourceFlow

suspend fun subscribe(client: CronetClient, url: String) {
    val request = Request.Builder().url(url).tag("feed").build()
    val options = EventSourceOptions.Builder()
        .idleTimeoutMillis(60_000)
        .maxEventBytes(1024 * 1024)
        .build()

    client.eventSourceFlow(request, options)
        .takeWhile { it.data != "[DONE]" }
        .collect { event -> println(event.data) }
}
```

Each collection starts a Call. Cancellation and early completion release the stream. SSE requires HTTP 200 with `text/event-stream`. HTTP 204 completes normally. Events include `id`, `type`, `data` and the latest valid `retryMillis` hint. By default each subscription makes a single attempt. Set `Last-Event-ID` to resume explicitly and handle application-specific markers such as `[DONE]` in the collector.

The client read timeout applies while waiting for headers. The event body idle timeout defaults to zero. The overall Call timeout still applies. Both a raw line and the joined event data default to a 1 MiB limit. Logging interceptors should skip body previews for event streams.

```java
import okcronet.sse.EventSource;
import okcronet.sse.EventSourceListener;
import okcronet.sse.EventSources;
import okcronet.http.Response;

// Inside a method with a CronetClient and Request
EventSource stream = EventSources.createFactory(client).newEventSource(
    request, new EventSourceListener() {
        @Override public void onEvent(EventSource stream, String id, String type, String data) {
            System.out.println(data);
        }

        @Override public void onFailure(EventSource stream, Throwable error, Response response) {
            if (error != null) error.printStackTrace();
        }
    });
```

Callbacks run serially on background threads. The listener receives `onOpen` when a stream is accepted, `onClosed` for normal completion and `onFailure` for errors or `stream.cancel()`. Callback responses expose metadata with an empty body.

### SSE lifecycle and metrics

```kotlin
import okcronet.CronetClient
import okcronet.http.Request
import okcronet.sse.EventSourceOptions
import okcronet.sse.SseEvent
import okcronet.sse.SseReconnectPolicy
import okcronet.sse.eventSourceSessionFlow

suspend fun observe(client: CronetClient, request: Request) {
    val options = EventSourceOptions.Builder()
        .firstEventTimeoutMillis(15_000)
        .idleTimeoutMillis(60_000)
        .sessionTimeoutMillis(600_000)
        .reconnectPolicy(
            SseReconnectPolicy.Builder()
                .maxRetries(5)
                .initialDelayMillis(1_000)
                .maxDelayMillis(30_000)
                .multiplier(2.0)
                .jitter(0.2)
                .retryOnHttp429(true)
                .retryOnHttp503(true)
                .build()
        )
        .build()
    client.eventSourceSessionFlow(request, options).collect { event ->
        when (event) {
            is SseEvent.Open -> println(event.response.code)
            is SseEvent.Message -> println(event.data)
            is SseEvent.Comment -> println(event.comment)
            is SseEvent.Retry -> println(event.retryMillis)
            is SseEvent.Reconnecting -> println("Retry #${event.attempt} in ${event.delayMillis} ms")
            is SseEvent.Closed -> println(event.metrics.eventCount)
        }
    }
}
```

`Open` delivers validated response metadata with an empty body. Comments and valid retry lines are delivered immediately, corresponding to `onComment` and `onRetry` in the callback API. The ordinary `eventSourceFlow` only emits data messages. HTTP 204 emits only `Closed`. Failures propagate as exceptions. The first-event timeout defaults to zero. It runs from header acceptance through the first complete data message, including time waiting for a read slot. Heartbeats and retry hints never reset it.

Each session event carries `metrics` with elapsed time from collection to headers, first message and current event, message count, received bytes, last event ID and negotiated protocol. Network bytes include decoded body prefetch. Custom response bodies report bytes consumed by the parser.

### Reconnection and resumption

Reconnection is off by default. The example above enables it for GET subscriptions without a body. Java callers can pass the same options to `EventSources.createFactory(client, options)`. POST requests and one-shot bodies are never replayed automatically. Stop collecting at application-specific end markers when consuming a finite stream.

- EOF, network loss, response header timeouts, first-event timeouts and idle reads can trigger another attempt. HTTP errors are terminal by default. Opt in separately for 429 and 503. HTTP 204 completes normally. Authentication failures, protocol errors, size limits, Call deadlines and cancellation end the subscription.
- `maxRetries` limits additional requests across the entire subscription, defaulting to five. Once exhausted, EOF emits `Closed` and failures propagate the last exception. The default delay starts at one second, doubles on each retry, varies by 20% and caps at 30 seconds. The latest SSE `retry` replaces the initial delay and sets a minimum, subject to the cap. HTTP `Retry-After` is an additional lower bound that may exceed the cap.
- Each retry sends the most recent `Last-Event-ID` committed by a blank line. An empty `id:` clears the header. An incomplete block cannot advance it. Resumption requires server support. Deduplicate messages in the application if needed.
- `Retry` is a server hint. `Reconnecting` announces a scheduled retry with a one-based `attempt`, `delayMillis` and a `cause` (null for EOF). Java receives `onReconnecting(source, event)`. Each accepted stream emits `Open`, with a single terminal callback for the subscription. Message counts, bytes and `metrics.reconnectCount` accumulate across connections. The latter counts only retries already started. Java callbacks can read the latest snapshot with `source.getMetrics()`.
- Each Call has its own timeout and each accepted connection starts a new first-event deadline. `sessionTimeoutMillis` covers the whole subscription including delays, defaults to zero (unlimited) and reports `SSE_SESSION` on expiry. Backoff holds no request or read slots. Cancel collection, call `stream.cancel()` or cancel by tag while waiting.

## Line and byte streams

```kotlin
import okcronet.coroutines.byteFlow
import okcronet.coroutines.lineFlow

client.lineFlow(request).collect { line -> println(line) }
client.byteFlow(request, chunkSize = 8192).collect { chunk -> println(chunk.size) }
```

Each example starts its own request. Both require HTTP 2xx, honor client timeouts and read at the collector's pace. Lines use UTF-8, default to a 1 MiB limit and include a final unterminated line. Each byte chunk is an independent ByteArray. Collect a Flow with a one-shot request body only once.

Event, line and byte streams share 64 concurrent blocking reads. Additional reads wait for a slot and can exit on cancellation or an overall Call timeout. The body idle timeout starts when a read waits for data.

## Cancel by tag

`client.cancelAll("feed")` matches an untyped tag by value, including a Class object used as the tag. For `.tag<MyTag>(value)`, cancel by key with `client.cancelAll<MyTag>()`, `client.cancelAllByType(MyTag::class)` or Java's `client.cancelAllByType(MyTag.class)`. Cancellation covers queued calls, running calls and open response bodies on the shared dispatcher. Cancellation also stops SSE sessions waiting to reconnect.

## HTTP logging

```kotlin
import okcronet.CronetClient
import okcronet.logging.HttpLoggingInterceptor

fun withLogs(client: CronetClient): CronetClient {
    val logging = HttpLoggingInterceptor { line -> println(line) }.apply {
        level = HttpLoggingInterceptor.Level.HEADERS
        redactHeader("X-Api-Key")
        maxBodyBytes = 4096
    }
    return client.newBuilder().addInterceptor(logging).build()
}
```

Levels are `NONE` (default), `BASIC`, `HEADERS` and `BODY`. Basic logging includes status, time to response headers, protocol and cache hits. URLs omit user info, queries and fragments. Authorization, Proxy-Authorization, Cookie and Set-Cookie are masked by default. The demo also masks X-Api-Key. BODY previews bounded text (64 KiB by default), skipping one-shot or custom uploads, streaming and unknown-length responses. Body contents are logged verbatim.

## POST
```kotlin
    // Create CronetClient
    val cronetClient = CronetClient.Builder(cronetEngine).build()

    // Build RequestBody
    val body: RequestBody = "jsonString".toRequestBody()

    // Build Request
    val request = Request.Builder()
        .url("https://www.fastly.com/quic-http-3")
        .post(body)
        .build()

    // Initiate network requests synchronously
    cronetClient.newCall(request).execute().use { response ->
        println(response.body?.string())
    }
```

For `FormBody`, `name(index)` and `value(index)` decode percent escapes as UTF-8 and treat `+` as a space. The charset in `FormBody.Builder(charset)` controls encoding only. Use `encodedName(index)` and `encodedValue(index)` for the wire representation.

## Download progress and short pauses

Run the download on an I/O thread. The convenience listener runs on the Android main thread and coalesces intermediate events over 100 ms. Use `downloadProgress(null)` to remove it.

```kotlin
val request = Request.Builder()
    .url("https://example.com/file.bin")
    .downloadProgress { downloadedBytes, totalBytes ->
        println("$downloadedBytes / $totalBytes")
    }
    .build()

cronetClient.newCall(request).execute().use { response ->
    check(response.isSuccessful)
    file.outputStream().use { output ->
        checkNotNull(response.body).byteStream().copyTo(output)
    }
}
```

Use `downloadProgress(executor, 100L) { call, event -> ... }` for detailed events. Progress counts body bytes delivered to Okio, including bytes buffered by prefetch or `peekBody()`. The total is -1 for transparent decompression or an unknown length. Reading EOF sets `bodyComplete`. Closing early drops queued progress.

Obtain `response.downloadControl` inside `use`. Another thread can call `pause()` and `resume()`. Pausing suspends the idle read timer while an explicit deadline still applies. Okio can serve already buffered bytes and one pending network read may complete. Use `call.cancel()` or `cronetClient.cancelAll()` to terminate a paused download.

`receivedBytes` counts body bytes from Cronet and `deliveredBytes` counts bytes handed to Okio. For a new request, resume from the synced file offset and check the resource validator and the 206 Content-Range before appending. The control manages a short pause within one response. The file task owns persistent checkpoints.

## Upload progress

Register progress on the request. The simple callback runs on Android's main thread. Intermediate updates are coalesced over 100 ms. The total is `-1` for a body of unknown length.

```kotlin
import okcronet.http.Request
import okcronet.http.RequestBody.Companion.toRequestBody

val request = Request.Builder()
    .url("https://example.com/upload")
    .post(file.toRequestBody())
    .uploadProgress { uploadedBytes, totalBytes ->
        println("$uploadedBytes / $totalBytes")
    }
    .build()
```

For a custom executor, interval in milliseconds and attempt number, use the detailed listener. Here `body` is a RequestBody and `executor` is a Java Executor.

```java
Request request = new Request.Builder()
    .url("https://example.com/upload")
    .post(body)
    .uploadProgress(executor, 100L, (call, event) -> {
        System.out.println(event.getAttempt() + " " + event.getUploadedBytes()
                + "/" + event.getTotalBytes() + " complete=" + event.getBodyComplete());
    })
    .build();
```

Progress counts bytes provided to Cronet, including multipart framing. Check the HTTP response for server success. Each successful rewind starts a new attempt from zero. An empty body completes at 0/0. Set the interval to 0 to request frequent updates. A busy listener may skip intermediate values. Call `uploadProgress(null)` to remove the listener.

## Request body ownership and replay

Keep files and byte arrays stable until the call finishes. Override `RequestBody.isOneShot()` to return `true` for a source that can be consumed at most once. Skip pre-reading it in interceptors and supply a fresh body for each call, including clones. A zero-length upload can skip `writeTo()`. A multipart body inherits this flag from any one-shot part.

`ForwardingRequestBody` exposes its `delegate` (`delegate()` in Java) and forwards the flag, type, length and writes. Override `length()` if a transformation changes the byte count, using `-1L` for an unknown length. The upload runs a wrapper as a custom stream so its `writeTo()` overrides take effect.

Passing a `ParcelFileDescriptor` transfers ownership to the upload, including through wrappers and nested parts. Supply a fresh descriptor for each call. Regular files start at byte zero. If you create an upload provider directly, close it even when no reads occur.

Within a single upload, the reader decides whether a 307 or 308 can replay the data. A bare regular descriptor can rewind. A top-level one-shot stream (including a wrapped descriptor), a custom stream over 1 MiB or one of unknown length can rewind only before reading starts. Other fixed-length custom streams up to 1 MiB are buffered. Custom multipart parts share 64 KiB of replay memory and spill to a temporary file, released when the upload closes.

# Proguard
You need to add obfuscation rules for `cronet`. If you are using the version officially provided by Google, it will be included automatically.


# Thanks
[okhttp](https://github.com/square/okhttp)

[cronet-transport-for-okhttp](https://github.com/google/cronet-transport-for-okhttp)
