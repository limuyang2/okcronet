<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/banner-dark.png" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/banner-light.png" />
  <img alt="okcronet" src="docs/assets/banner-light.png" width="100%" />
</picture>

# okcronet
A network request library similar to OKHTTP, implemented using Cronet

[中文](https://github.com/limuyang2/okcronet/blob/main/README_CN.md)

# Why
Google provides a bridge implementation from `okhttp` to `Cronet` [cronet-transport-for-okhttp](https://github.com/google/cronet-transport-for-okhttp/), but as in `README` As described in the `Incompatibilities` content, you cannot use the source code to improve its functionality.

Therefore, the goal of the okcronet project is to solve the problems of HTTP3/QUIC support provided by interceptors implemented by `Cronet`.

For answers about `okhttp`'s support for HTTP3/QUIC, you can view this [issues](https://github.com/square/okhttp/issues/907).

# Advantages of okcronet
* Easy to use, consistent with OkHttp usage
* Supports HTTP3/QUIC, which can provide better network performance
* Supports all features of Cronet, such as caching, thread pools, proxies, etc.

# Import
You need to reference both the OkCronet library and the Cronet library.
## okcronet Library:
```
implementation("io.github.limuyang2:okcronet:1.1.0")
```

## Cronet Library:
### Google Official Cronet:
#### Way 1
[Google Latest Version](https://maven.google.com/web/index.html?#org.chromium.net)
```
implementation("org.chromium.net:cronet-api:119.6045.31")
implementation("org.chromium.net:cronet-common:119.6045.31")
implementation("org.chromium.net:cronet-embedded:119.6045.31")
```
#### Way 2
The packages officially provided by Google are not the latest. If you want to use the latest version synchronized with `chromium`, you can visit the official storage bucket to obtain it.[google cloud](https://console.cloud.google.com/storage/browser/chromium-cronet/android;tab=objects?inv=1&invt=Abmz0w&prefix=&forceOnObjectsSortingFiltering=true)


### Google Play Cronet:
Reference link - [android develop](https://developer.android.com/develop/connectivity/cronet/start#kts)
```
implementation("com.google.android.gms:play-services-cronet:18.1.0")
```

# Using
The usage is consistent with the usage of okhttp. There is just one more `CronetEngine` creation work.
## Build a globally unique CronetEngine
```kotlin
    // cronetEngine needs to maintain global uniqueness and cannot be created repeatedly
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

Keep files and byte arrays stable until the call finishes. Passing a ParcelFileDescriptor transfers ownership to the upload. Large or unknown-length custom streams at the top level are one-shot after reading starts. Custom multipart parts share a 64 KiB replay buffer and spill to a temporary file above that limit. Closing the provider releases the replay storage.

# Proguard
You need to add obfuscation rules for `cronet`. If you are using the version officially provided by Google, it will be included automatically.


# Thanks
[okhttp](https://github.com/square/okhttp)

[cronet-transport-for-okhttp](https://github.com/google/cronet-transport-for-okhttp)
