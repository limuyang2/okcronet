<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/banner-dark.png" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/banner-light.png" />
  <img alt="okcronet" src="docs/assets/banner-light.png" width="100%" />
</picture>

# okcronet

[English](README.md) · [Maven Central](https://central.sonatype.com/artifact/io.github.limuyang2/okcronet/2.1.0) · [2.1.0 发布说明](https://github.com/limuyang2/okcronet/releases/tag/2.1.0)

okcronet 是基于 Cronet 的 Android HTTP 客户端，提供与 OkHttp 风格相近的请求和拦截器 API，并通过 Cronet 支持 HTTP/3 和 QUIC。

okcronet 直接管理请求的执行、标头和超时，让拦截器能参与请求的整个生命周期。设计背景可参考 [Google 的 Cronet 与 OkHttp 桥接方案](https://github.com/google/cronet-transport-for-okhttp/)和 [OkHttp 关于 QUIC 的讨论](https://github.com/square/okhttp/issues/907)。

## 2.1.0 新功能

- 使用 [Kotlin 协程](#kotlin-协程)等待响应、直接读取成功响应的正文，或在代码块中处理响应并由库自动关闭。
- 通过 Kotlin Flow 或 Java 回调接收 [SSE 事件流](#sse-事件流)。[自动重连与续订](#自动重连与续订)默认关闭，仅适用于无正文的 GET 请求。
- [按行或字节块读取](#按行或字节块读取)流式响应，或[按 Tag 取消请求](#按-tag-取消请求)。开启 [HTTP 日志](#http-日志)后，常见敏感标头默认脱敏。

# 引用

在仓库配置中加入 `mavenCentral()` 和 `google()`。引入 okcronet 后，从下方选择一种 Cronet 接入方式。

## 引入本库

```kotlin
implementation("io.github.limuyang2:okcronet:2.1.0")
```

> **从 2.0.x 升级时，请移除 `io.github.limuyang2:okcronet-coroutines`，避免重复类冲突。** 协程扩展已并入核心库。将 `call.executeAsync()` 替换为 `call.awaitResponse()`，并导入 `okcronet.coroutines.awaitResponse`。旧方法仍保留为已弃用的兼容别名。

2.1.0 核心库使用 Kotlin 2.5.0 工具链构建，生成 Kotlin 2.3 元数据和 JVM 1.8 字节码。已通过 Kotlin Gradle 插件 2.2.10、2.3.20、2.4.21 和 2.5.0 的独立 Android 项目编译验证。Okio 和 kotlinx-coroutines-core 由 okcronet 传递引入。具体配置见[兼容性验证](docs/2.1.0-streaming-plan.md#7-消费者兼容性)。

## 引入 Cronet 库

### 内置 Cronet 原生库

#### Google Maven（推荐）
[MvnRepository 最新版本](https://mvnrepository.com/artifact/org.chromium.net/cronet) · [Google Maven 索引](https://dl.google.com/dl/android/maven2/org/chromium/net/group-index.xml)
```kotlin
// Cronet 核心 API（含 Android 14+ 系统 HttpEngine 与降级实现，替代已废弃的 cronet-api / cronet-common）
implementation("org.chromium.net:cronet:500.1.0")
// 内置本地 so 实现（不依赖 Google Play 服务，替代已废弃的 cronet-embedded）
implementation("org.chromium.net:cronet-bundled:500.1.0")
```
#### Chromium 快照
如需使用与 `chromium` 同步的最新构建产物，可前往官方存储桶获取：[Google Cloud Storage](https://console.cloud.google.com/storage/browser/chromium-cronet/android;tab=objects?inv=1&invt=Abmz0w&prefix=&forceOnObjectsSortingFiltering=true)

### 海外 Google Play
参考链接：[Android Developers](https://developer.android.com/develop/connectivity/cronet/start#kts)
```kotlin
// 面向 Google Play 的海外 App，复用 Google Play 提供的 Cronet，无需在 APK 中打包 so 文件
implementation("org.chromium.net:cronet:500.1.0")
implementation("com.google.android.gms:play-services-cronet:18.1.1")
```

# 如何使用

## 创建共享的 CronetEngine

创建 [CronetEngine](https://developer.android.com/develop/connectivity/cronet) 后，将它传给 `CronetClient.Builder`，在多个请求间复用。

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

## 调度与超时

`enqueue()` 默认最多并发 64 个请求，每个原始主机最多 16 个。可以通过 `setDispatcher()` 传入自定义调度器，调整 `Dispatcher.maxRequests` 和 `maxRequestsPerHost`。调度器按入队顺序扫描，跳过已满额的主机，回调返回后释放并发名额。`execute()` 在调用线程执行。

`setCallTimeoutMillis()` 默认值为 `0L`，即不限总时长。总超时与 `call.timeout()` 设置的截止时间取较早者，覆盖排队、Cookie、重定向、上传和下载，直到正文读到 EOF 或关闭，暂停期间仍计时。`onResponse` 交付响应后，超时会在读取正文时抛出 `CronetTimeoutException`。

`CronetClient.newBuilder()` 复制配置、拦截器列表和请求注解。派生客户端共享引擎，默认也共享调度器的并发限制和 `cancelAll()` 取消范围。需要独立调度时可调用 `setDispatcher()` 或 `setCallbackExecutorService()`，显式指定的调度器优先。

在拦截器中，对 `withReadTimeout()` 或 `withWriteTimeout()` 返回的新链调用 `proceed()`，超时设置仅作用于本次调用及其重定向。传入 0 可关闭对应的空闲超时，Call 总截止时间仍然生效。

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
    // 创建 CronetClient
    val cronetClient = CronetClient.Builder(cronetEngine).build()

    // 构建 Request
    val request = Request.Builder()
        .url("https://www.fastly.com/quic-http-3")
        .get()
        .build()

    // 同步方式发起网络请求
    cronetClient.newCall(request).execute().use { response ->
        println(response.body?.string())
    }

```

`response.header(name, defaultValue)` 返回最后一个匹配值，缺失时返回默认值（省略时为 `null`）。`response.headers(name)` 按顺序返回全部匹配值。两者都忽略名称大小写，并复用缓存的 `response.headers`。

## Kotlin 协程

使用 `awaitResponse()` 获取任意 HTTP 状态的响应，并自行管理响应体。也可以使用[代码块重载](#自动关闭响应与-http-错误)，由库自动关闭响应。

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

每个 Call 只能执行一次。`awaitResponse()` 通过 `enqueue()` 发起请求，非 2xx 响应也会正常返回。等待期间取消协程会取消 Call 并关闭尚未交付的响应体，请求超时会抛出 `CronetTimeoutException`。返回后由调用方持有响应，请在 I/O 调度器上执行阻塞读取，并用 `use` 关闭响应。

### 自动关闭响应与 HTTP 错误

`call.awaitResponse { response -> ... }` 和 `client.awaitResponse(request) { ... }` 在 IO 调度器执行同步转换，所有 HTTP 状态都传给代码块。请在块内读完需要的内容。返回、异常和协程取消时库负责释放正文，取消也会中断阻塞读取。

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

`awaitString()`、`awaitBytes()` 和 `awaitByteString()` 将成功正文整体读入内存，每次调用需要新 Call。快捷读取、行流、字节流和 SSE 拒绝的 HTTP 状态会抛出 `HttpStatusException`（继承 `ProtocolException`），提供 `code`、`url`、`headers`、`requestId`（X-Request-ID）和 `retryAfterMillis`。错误正文预览默认关闭。示例按最多 4096 字节、500 毫秒读取，可从 `e.errorBodyPreview` 取得已收到的 ByteString 前缀。

`response.retryAfterMillis()` 支持秒数和 HTTP 日期，过期返回 0，缺失、重复或无效返回 null。`CronetTimeoutException.phase` 标明 `CALL`、`RESPONSE_HEADERS`（含 Cookie 等待）、`READ`、`WRITE`、`FIRST_EVENT`、`SSE_SESSION` 或 `UNKNOWN`。

## SSE 事件流

从 2.1.0 起，核心库提供 GET 订阅和 POST 流式响应。传入构建好的 Request，保留方法、请求体和自定义标头，自动禁用缓存并在缺失时设置 `Accept: text/event-stream`。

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

每次收集创建一个 Call，取消收集或提前结束会释放连接。响应须为 HTTP 200 和 `text/event-stream`，204 正常结束。每个事件包含 `id`、`type`、`data` 和最近的有效 `retryMillis` 提示。默认每次订阅只发起一次请求。业务可以通过 `Last-Event-ID` 手动续订，也可以自行判断示例中的结束标记。

等待响应头沿用 Client 的读取超时，事件正文空闲超时默认 0，Call 总超时始终有效。单行和单个事件拼接后的 data 默认各限制 1 MiB。日志拦截器应跳过事件流的正文预读。

```java
import okcronet.sse.EventSource;
import okcronet.sse.EventSourceListener;
import okcronet.sse.EventSources;
import okcronet.http.Response;

// 在持有 CronetClient 和 Request 的方法中调用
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

回调在后台串行执行。成功建立事件流后回调 `onOpen`，正常结束回调 `onClosed`，失败或主动调用 `stream.cancel()` 回调 `onFailure`。回调中的 Response 提供元数据和空正文。

### SSE 生命周期和指标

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

`Open` 在响应通过校验后发出，包含空正文的响应元数据。注释和合法的 retry 行即时交付，对应回调 API 的 `onComment` 和 `onRetry`。普通 `eventSourceFlow` 只交付数据消息。HTTP 204 只发出 `Closed`，读取错误通过异常传递。首事件超时默认 0，从接受响应头开始计时，包含等待读取名额的时间，心跳和 retry 不会重置期限，收到第一条完整数据消息后解除。

每个会话事件的 `metrics` 提供从收集开始到收到响应头、首条消息和当前事件的耗时，以及消息数、已接收字节、最近事件 ID 和协商协议。网络响应的字节数包含解码后预取的正文，自定义响应体按解析器已消费字节计数。

### 自动重连与续订

自动重连默认关闭。上例给无正文的 GET 订阅启用重连，Java 可以将同一组选项传给 `EventSources.createFactory(client, options)`。POST 和一次性请求体不会自动重放。流式生成等有业务结束标记的请求仍由调用方决定何时停止收集。

- 正常 EOF、网络中断、响应头超时、首事件超时和读取空闲超时可触发重连。默认不重试 HTTP 错误，可分别开启 429 和 503。HTTP 204 正常结束，鉴权失败、协议错误、事件超限、Call 总超时和主动取消都会结束订阅。
- `maxRetries` 是整个订阅的额外请求上限，默认 5 次。用尽后，正常 EOF 发出 `Closed`，失败则抛出最后一次异常。默认从 1 秒起按 2 倍退避，随机抖动 20%，上限 30 秒。最新的 SSE `retry` 替换初始间隔并作为最短等待，受该上限约束。HTTP `Retry-After` 是额外的等待下限，可以超过上限。
- 每次重连携带最近一个由空行提交的 `Last-Event-ID`。空 `id:` 清除该请求头，断线时未提交的 ID 会丢弃。续订依赖服务端支持，业务仍需按需去重。
- `Retry` 是服务端提示。`Reconnecting` 表示客户端将再次请求，包含从 1 开始的 `attempt`、等待毫秒数和 `cause`（正常 EOF 时为 null）。Java 对应 `onReconnecting(source, event)`。每次成功连接都会触发 `Open`，整个订阅只触发一次终态回调。消息数、字节数和 `metrics.reconnectCount` 按会话累计，后者只统计已开始的重连。Java 回调可通过 `source.getMetrics()` 读取最新快照。
- 每个 Call 独立计时，首事件超时在每次连接时重新开始。`sessionTimeoutMillis` 限制整个订阅（含退避），默认 0 表示不限，超时阶段为 `SSE_SESSION`。退避不占用请求和读取名额，等待期间可取消收集、调用 `stream.cancel()` 或按 Tag 取消。

## 按行或字节块读取

```kotlin
import okcronet.coroutines.byteFlow
import okcronet.coroutines.lineFlow

client.lineFlow(request).collect { line -> println(line) }
client.byteFlow(request, chunkSize = 8192).collect { chunk -> println(chunk.size) }
```

以上示例各自发起请求。两者均要求 HTTP 2xx，沿用 Client 超时，按消费速度读取。行流使用 UTF-8，默认每行最多 1 MiB，保留末尾无换行符的一行。字节流每次交付独立的 ByteArray。一次性请求体的 Flow 只能收集一次。

事件流、行流和字节流共用 64 个阻塞读取名额。名额用满时，后续读取会排队，仍可通过取消或 Call 总超时退出。正文空闲超时从实际等待读取时开始计时。

## 按 Tag 取消请求

`client.cancelAll("feed")` 按普通 Tag 的值取消请求，传入 Class 对象也按值匹配。通过 `.tag<MyTag>(value)` 添加类型 Tag 后，使用 `client.cancelAll<MyTag>()`、`client.cancelAllByType(MyTag::class)` 或 Java 的 `client.cancelAllByType(MyTag.class)` 按键取消。范围包括共享 Dispatcher 的排队请求、运行请求和已返回但仍在读取的正文。取消范围也包括处于重连等待期的 SSE 会话。

## HTTP 日志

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

可选级别为 `NONE`（默认）、`BASIC`、`HEADERS`、`BODY`。基础日志包含状态、响应头耗时、协议和缓存命中。日志省略 URL 用户信息、查询和片段，默认遮盖 Authorization、Proxy-Authorization、Cookie 和 Set-Cookie。Demo 还遮盖 X-Api-Key。BODY 只预览受限的文本，默认最多 64 KiB，跳过一次性或自定义上传、流式和未知长度响应。正文内容按原文输出。

## POST
```kotlin
    // 创建 CronetClient
    val cronetClient = CronetClient.Builder(cronetEngine).build()

    // 构建 RequestBody
    val body: RequestBody = "jsonString".toRequestBody()

    // 构建 Request
    val request = Request.Builder()
        .url("https://www.fastly.com/quic-http-3")
        .post(body)
        .build()

    // 同步方式发起网络请求
    cronetClient.newCall(request).execute().use { response ->
        println(response.body?.string())
    }
```

`FormBody` 的 `name(index)` 和 `value(index)` 按 UTF-8 解码百分号转义，并将 `+` 视为空格。`FormBody.Builder(charset)` 的字符集只用于编码。需要原始编码内容时使用 `encodedName(index)` 和 `encodedValue(index)`。

## 下载进度与短暂停

在 I/O 线程执行下载。便捷监听器在 Android 主线程回调，默认按 100 ms 合并中间事件，`downloadProgress(null)` 可移除监听。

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

详细回调使用 `downloadProgress(executor, 100L) { call, event -> ... }`。进度按已交给 Okio 的正文计数，包含预取和 `peekBody()` 拉入缓存的数据。透明解压或总长度未知时，`totalBytes` 为 -1。读到 EOF 后 `bodyComplete` 为 true。提前关闭会取消待投递的进度。

在 `use` 内取得 `response.downloadControl`，可从其他线程调用 `pause()` 和 `resume()`。暂停期间阻塞的读取会等待恢复，已缓存的数据仍可消费，最多一块在途数据可能继续到达。暂停挂起空闲读取计时，显式 deadline 继续生效。`call.cancel()` 和 `cronetClient.cancelAll()` 可终止暂停中的请求。

`receivedBytes` 表示 Cronet 已返回的正文字节，`deliveredBytes` 表示交给 Okio 的字节。跨请求续传应以实际同步到文件的偏移为准，按资源校验器和 `Content-Range` 校验 206 后再追加。当前提供同一响应的短时暂停与恢复，持久化检查点由文件任务管理。

## 上传进度

在 Request 上注册监听器。便捷回调在 Android 主线程执行，中间进度默认按 100 ms 合并。总长度未知时，`totalBytes` 为 `-1`。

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

详细回调支持指定执行器和毫秒间隔，事件包含上传轮次。示例中的 `body` 是 RequestBody，`executor` 是 Java Executor。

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

进度按已提供给 Cronet 的请求体字节统计，包含 Multipart 的头部和边界。服务端处理结果以 HTTP 响应为准。每次成功回退后轮次加一，字节数从零重新累计。空请求体完成时为 0/0。间隔设为 0 可提高通知频率，监听器繁忙时仍会合并中间值。使用 `uploadProgress(null)` 移除监听。

## 请求体所有权与重传

上传期间请保持文件和字节数组内容稳定。对于最多消费一次的数据源，覆写 `RequestBody.isOneShot()` 返回 `true`。拦截器应跳过预读，每次调用（含克隆）都要使用新的请求体。零长度上传可能跳过 `writeTo()`。Multipart 中任一 Part 声明一次性，整个请求体就具有该标记。

`ForwardingRequestBody` 公开 `delegate`（Java 调用 `delegate()`），默认转发一次性标记、类型、长度和写入操作。转换改变字节数时应覆写 `length()`，长度未知时返回 `-1L`。上传时包装体按自定义流处理，以执行包装器的 `writeTo()`。

传入 `ParcelFileDescriptor` 后由上传方负责关闭，覆盖多层包装和嵌套 Part。每次调用应提供新描述符。普通文件从起点读取。自行创建上传 Provider 时，即使从未读取也要关闭它。

同一次上传中，307、308 能否重传由 Reader 决定。直接传入的普通文件描述符可以回退。顶层一次性流（含包装后的描述符）、大于 1 MiB 或长度未知的自定义流仅在首读前可回退。其他不超过 1 MiB 的定长自定义流会缓存回放。Multipart 中的自定义 Part 共享 64 KiB 回放缓存，超出后使用临时文件，上传关闭时释放占用。

# 混淆
你需要增加 cronet 的混淆规则。如果你是用 Google 官方提供的版本，则会自动包含。


# Thanks
[okhttp](https://github.com/square/okhttp)

[cronet-transport-for-okhttp](https://github.com/google/cronet-transport-for-okhttp)
