package io.github.limuyang2.okcronet.demo

import okcronet.sse.SseMetrics
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class DemoTab(val label: String) {
    Request("请求"),
    Events("SSE"),
    Transfer("传输"),
    Logs("日志"),
}

enum class HttpMethod(val hasBody: Boolean) {
    GET(false),
    POST(true),
    PUT(true),
    DELETE(false),
}

enum class TransferMode(val label: String) {
    Download("下载与暂停"),
    Upload("上传与进度"),
}

enum class UploadMode(val label: String) {
    RawFile("文件直传"),
    MultipartForm("Multipart 表单"),
}

enum class TransferStatus(val label: String) {
    Idle("就绪"),
    Running("进行中"),
    Pausing("正在暂停"),
    Paused("已暂停"),
    Completed("已完成"),
    Canceled("已取消"),
    Failed("失败"),
}

data class RequestPreset(
    val label: String,
    val method: HttpMethod,
    val url: String,
    val body: String = "",
)

data class DownloadPreset(
    val label: String,
    val url: String,
)

data class UploadSizeOption(
    val label: String,
    val bytes: Int,
)

data class HeaderPair(
    val name: String,
    val value: String,
)

data class RequestMetrics(
    val url: String,
    val protocol: String,
    val statusCode: Int,
    val statusText: String,
    val ttfbMs: Long?,
    val totalDurationMs: Long?,
    val dnsMs: Long?,
    val connectMs: Long?,
    val sslMs: Long?,
    val receivedBytes: Long,
    val wasCached: Boolean,
    val proxyServer: String,
)

data class RequestUiState(
    val url: String = DefaultRequestPresets.first().url,
    val method: HttpMethod = HttpMethod.GET,
    val requestBody: String = """{"client":"okcronet","protocol":"http3"}""",
    val disableCache: Boolean = true,
    val followRedirects: Boolean = true,
    val isLoading: Boolean = false,
    val metrics: RequestMetrics? = null,
    val responseHeaders: List<HeaderPair> = emptyList(),
    val responseBody: String = "",
    val errorMessage: String? = null,
)

data class EventStreamUiState(
    val url: String = "",
    val post: Boolean = false,
    val body: String = """{"stream":true}""",
    val autoReconnect: Boolean = false,
    val reconnectAttempt: Int? = null,
    val reconnectDelayMillis: Long? = null,
    val status: TransferStatus = TransferStatus.Idle,
    val metrics: SseMetrics? = null,
    val elapsedMillis: Long = 0,
    val commentCount: Long = 0,
    val retryMillis: Long? = null,
    val messages: List<String> = emptyList(),
    val errorMessage: String? = null,
) {
    val eventCount: Long get() = metrics?.eventCount ?: 0
}

data class DownloadUiState(
    val url: String = DefaultDownloadUrl,
    val status: TransferStatus = TransferStatus.Idle,
    val canPause: Boolean = false,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val receivedBytes: Long = 0L,
    val deliveredBytes: Long = 0L,
    val speedBytesPerSec: Double = 0.0,
    val negotiatedProtocol: String = "",
    val elapsedMs: Long = 0L,
    val savedFilePath: String? = null,
    val resumeHint: String? = null,
    val errorMessage: String? = null,
) {
    val isActive: Boolean
        get() = status == TransferStatus.Running || status == TransferStatus.Pausing ||
            status == TransferStatus.Paused

    val progress: Float?
        get() = if (totalBytes > 0L) {
            (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }
}

data class UploadUiState(
    val url: String = "https://httpbin.org/post",
    val mode: UploadMode = UploadMode.MultipartForm,
    val sizeBytes: Int = DefaultUploadSizeOptions[1].bytes,
    val status: TransferStatus = TransferStatus.Idle,
    val attempt: Int = 0,
    val uploadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val bodyComplete: Boolean = false,
    val speedBytesPerSec: Double = 0.0,
    val statusCode: Int? = null,
    val negotiatedProtocol: String = "",
    val elapsedMs: Long = 0L,
    val responsePreview: String = "",
    val errorMessage: String? = null,
) {
    val progress: Float?
        get() = if (totalBytes > 0L) {
            (uploadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }
}

data class RequestLogEntry(
    val id: Long,
    val timestampMillis: Long,
    val method: String,
    val url: String,
    val statusCode: Int,
    val statusMessage: String,
    val protocol: String,
    val wasCached: Boolean,
    val requestHeaders: List<HeaderPair>,
    val responseHeaders: List<HeaderPair>,
    val bodyPreview: String,
)

val DefaultRequestPresets = listOf(
    RequestPreset(
        label = "GitHub",
        method = HttpMethod.GET,
        url = "https://www.github.com",
    ),
    RequestPreset(
        label = "HTTP/3 Fastly",
        method = HttpMethod.GET,
        url = "https://www.fastly.com/quic-http-3",
    ),
    RequestPreset(
        label = "HTTPBin GET",
        method = HttpMethod.GET,
        url = "https://httpbin.org/get",
    ),
    RequestPreset(
        label = "HTTPBin POST",
        method = HttpMethod.POST,
        url = "https://httpbin.org/post",
        body = """{"library":"okcronet","compose":true,"kotlin":"2.5.0"}""",
    ),
)

const val DefaultDownloadUrl = "https://media.w3.org/2010/05/sintel/trailer.mp4"

val DefaultDownloadPresets = listOf(
    DownloadPreset(
        label = "Sintel Trailer MP4",
        url = DefaultDownloadUrl,
    ),
    DownloadPreset(
        label = "Cloudflare 10 MB",
        url = "https://speed.cloudflare.com/__down?bytes=10485760",
    ),
    DownloadPreset(
        label = "HTTPBin 1 MB",
        url = "https://httpbin.org/bytes/1048576",
    ),
)

val DefaultUploadSizeOptions = listOf(
    UploadSizeOption(label = "64 KB", bytes = 64 * 1024),
    UploadSizeOption(label = "512 KB", bytes = 512 * 1024),
    UploadSizeOption(label = "2 MB", bytes = 2 * 1024 * 1024),
)

fun formatBytes(bytes: Long): String {
    if (bytes < 0L) return "未知"
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / 1024.0)
}

fun formatSpeed(bytesPerSec: Double): String {
    if (bytesPerSec <= 0.0) return "--"
    return "${formatBytes(bytesPerSec.toLong())}/s"
}

fun formatDuration(ms: Long?): String {
    if (ms == null || ms < 0L) return "--"
    return if (ms < 1000L) "${ms} ms" else String.format(Locale.US, "%.2f s", ms / 1000.0)
}

fun formatTimestamp(timestampMillis: Long): String {
    val formatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    return formatter.format(Date(timestampMillis))
}
