# okcronet
类似 okhttp 的网络请求库，使用 Cronet 实现

# Why
Google 提供了一个 `okhttp` 到 `Cronet` 的桥接实现 [cronet-transport-for-okhttp](https://github.com/google/cronet-transport-for-okhttp/)，但是正如 `README` 中[不兼容性]中所说的，由于无法修改okhttp中的代码，无法完善其功能，例如标头、超时处理等等。

因此，okcronet 项目的目标是，解决使用 `Cronet` 实现的拦截器来提供的 HTTP3/QUIC 支持中存在的问题。

关于 `okhttp` 在对 HTTP3/QUIC 的支持性方面的解答，可以查看此[issues](https://github.com/square/okhttp/issues/907)。

## okcronet 的优势
* 使用简单，与 OkHttp 使用方式保持一致
* 支持 HTTP3/QUIC，可以提供更好的网络性能
* 支持 Cronet 的所有功能，例如缓存、线程池、代理等

# 引用
你需要同时引用本库以及 Cronet 库。
关于 Cronet 的引用，你可以使用任何 Cronet 的实现库，只要它遵守 cronet-api 

## 引入本库
```
    // 引入本库
    implementation("io.github.limuyang2:okcronet:1.1.0")
```

## 引入 Cronet 库
### 中国大陆内
#### 方式1
[Google最新版本地址](https://maven.google.com/web/index.html?#org.chromium.net)
```
    // 示例，这是直接引入 Google 官方提供的 Cronet，并且包含本地 so 库的 lib
    implementation("org.chromium.net:cronet-api:119.6045.31")
    implementation("org.chromium.net:cronet-common:119.6045.31")
    implementation("org.chromium.net:cronet-embedded:119.6045.31")
```
#### 方式2
Google 官方提供的包不是最新的，如你想使用与`chromium`同步的最新版本，可以访问官方的存储桶获得[google cloud](https://console.cloud.google.com/storage/browser/chromium-cronet/android;tab=objects?inv=1&invt=Abmz0w&prefix=&forceOnObjectsSortingFiltering=true)

### 海外 Google Play
```
    // 如果你是直接使用 Google Play 的海外app，不需要考虑中国大陆的情况，可以直接使用 Google Play 提供的 so，不需要在APK中打包 so 文件
    // 参考链接 https://developer.android.com/develop/connectivity/cronet/start#kts
    //
    implementation("com.google.android.gms:play-services-cronet:18.1.0")
```



# 如何使用
整体使用方式与 okhttp 使用方式保持一致。只是多了一个 `CronetEngine` 的创建工作。

## 构建唯一的 CronetEngine
具体的 api 说明请参考 [Cronet](https://developer.android.com/develop/connectivity/cronet)
```kotlin
    // cronetEngine 需要要保持全局唯一性，不可重复创建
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
    cronetClient.newCall(request).execute()

```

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
    cronetClient.newCall(request).execute()
```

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

上传期间请保持文件和字节数组内容稳定。传入的 ParcelFileDescriptor 由上传方负责关闭。顶层大型或未知长度的自定义流开始消费后只能使用一次。Multipart 中的自定义 Part 共享 64 KiB 回放缓存，超出后使用临时文件，关闭 Provider 时释放占用。

# 混淆
你需要增加 cronet 的混淆规则。如果你是用 Google 官方提供的版本，则会自动包含。


# Thanks
[okhttp](https://github.com/square/okhttp)

[cronet-transport-for-okhttp](https://github.com/google/cronet-transport-for-okhttp)
