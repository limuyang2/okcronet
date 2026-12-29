package io.github.limuyang2.okcronet.demo

import okcronet.Call
import okcronet.CronetClient
import okcronet.http.Request
import okcronet.http.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** One file transfer. Each resumed attempt gets a new HTTP call and a single writer. */
internal class DemoDownload(
    private val client: CronetClient,
    private val url: String,
    private val destination: File,
) {
    private val partial = File(destination.parentFile, "${destination.name}.part")
    private var offset = 0L
    private var total = -1L
    private var etag: String? = null
    private var resourceUrl: String? = null
    private var elapsedNanos = 0L

    @Volatile
    private var stopped = false

    @Volatile
    private var activeCall: Call? = null

    fun stop() {
        stopped = true
        activeCall?.cancel()
    }

    /** Called only after the previous attempt has left its use blocks. */
    fun resume() {
        stopped = false
    }

    fun discard() {
        partial.delete()
    }

    fun run(onProgress: (DownloadUiState) -> Unit): DownloadUiState {
        val start = System.nanoTime()
        val previous = offset
        val resumeTag = etag?.takeIf { previous > 0 && partial.length() == previous }
        val request = Request.Builder().url(url).disableCache()
            .header("Accept-Encoding", "identity")
            .apply {
                if (resumeTag != null) {
                    header("Range", "bytes=$previous-")
                    header("If-Range", resumeTag)
                } else {
                    header("Range", "bytes=0-")
                }
            }.build()
        try {
            execute(request).use { response ->
                if (response.code != 416) {
                    val base = if (response.code == 206 && resumeTag != null) previous else 0L
                    return save(response, base, start, onProgress)
                }
            }
            // An unsatisfiable range cannot prove the partial file is complete.
            execute(request.newBuilder().removeHeader("Range").removeHeader("If-Range").build()).use {
                return save(it, 0L, start, onProgress)
            }
        } finally {
            activeCall = null
        }
    }

    private fun execute(request: Request): Response {
        val call = client.newCall(request)
        activeCall = call
        if (stopped) throw IOException("下载已取消")
        return call.execute()
    }

    private fun save(
        response: Response,
        base: Long,
        start: Long,
        onProgress: (DownloadUiState) -> Unit,
    ): DownloadUiState {
        val body = checkNotNull(response.body)
        val headers = response.headers
        val identity = headers.values("Content-Encoding").all { it.equals("identity", true) }
        val tag = headers.values("ETag").singleOrNull()?.takeIf { STRONG_ETAG.matches(it) }
        val size = when (response.code) {
            200 -> body.contentLength()
            206 -> {
                if (!identity) throw IOException("分段响应使用了压缩编码，无法安全续传")
                if (base > 0 && (tag != etag || resourceUrl != response.url)) {
                    throw IOException("资源已变化，请重新下载")
                }
                val range = headers.values("Content-Range").singleOrNull()
                validateRange(range, base, body.contentLength(), if (base > 0) total else -1L)
            }
            else -> throw IOException("HTTP ${response.code} ${response.message}")
        }
        if (stopped) throw IOException("下载已取消")
        val control = response.downloadControl
        val startedAt = elapsedNanos
        val input = body.byteStream()
        var tick = start
        var tickBytes = base
        val buffer = ByteArray(16 * 1024)
        val initial = DownloadUiState(
            url = url,
            status = TransferStatus.Running,
            canPause = true,
            totalBytes = size,
            negotiatedProtocol = response.negotiatedProtocol.orEmpty().ifBlank { "http/1.1" },
            resumeHint = if (offset > 0 && base == 0L) "本次无法安全续传，已从头下载" else null,
        )

        fun snapshot(now: Long, speed: Double) = initial.copy(
            downloadedBytes = offset,
            receivedBytes = control?.let { base + it.receivedBytes } ?: offset,
            deliveredBytes = control?.let { base + it.deliveredBytes } ?: offset,
            elapsedMs = (startedAt + now - start) / 1_000_000L,
            speedBytesPerSec = speed,
        )

        FileOutputStream(partial, base > 0).use { output ->
            if (output.channel.size() != base) throw IOException("缓存文件长度已变化，请重新下载")
            offset = base
            total = size
            resourceUrl = response.url
            etag = tag?.takeIf { identity }
            onProgress(snapshot(start, 0.0))

            while (!stopped) {
                val count = try {
                    input.read(buffer)
                } catch (e: IOException) {
                    if (stopped) break
                    throw e
                }
                if (count == -1 || stopped) break
                if (size >= 0 && count > size - offset) throw IOException("下载数据超出声明长度")
                output.write(buffer, 0, count)
                offset += count
                val now = System.nanoTime()
                val interval = now - tick
                if (interval >= 100_000_000L) {
                    onProgress(snapshot(now, (offset - tickBytes) * 1_000_000_000.0 / interval))
                    tick = now
                    tickBytes = offset
                }
            }
            output.fd.sync()
        }
        if (partial.length() != offset) throw IOException("下载文件长度异常")
        val now = System.nanoTime()
        elapsedNanos += now - start
        val state = snapshot(now, 0.0)
        if (stopped && (size < 0 || offset < size)) {
            return state.copy(
                status = TransferStatus.Paused,
                resumeHint = if (offset > 0 && etag == null) {
                    "缺少可靠的文件版本标识，继续时将从头下载"
                } else null,
            )
        }
        if (size >= 0 && offset != size) throw IOException("下载文件不完整")
        if (!partial.renameTo(destination)) throw IOException("无法保存下载文件")
        return state.copy(
            status = TransferStatus.Completed,
            canPause = false,
            totalBytes = offset,
            savedFilePath = destination.name,
            speedBytesPerSec = offset * 1_000_000_000.0 / elapsedNanos.coerceAtLeast(1L),
        )
    }

    private companion object {
        val STRONG_ETAG = Regex("\"[!#-~]*\"")
        val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

        fun validateRange(header: String?, start: Long, length: Long, expectedTotal: Long): Long {
            val parts = header?.let { CONTENT_RANGE.matchEntire(it)?.groupValues }
                ?: throw IOException("缺少有效的 Content-Range")
            val end = parts[2].toLongOrNull()
            val size = parts[3].toLongOrNull()
            if (size == null || size <= start || parts[1].toLongOrNull() != start ||
                end != size - 1 || (length >= 0 && length != size - start) ||
                (expectedTotal >= 0 && expectedTotal != size)
            ) {
                throw IOException("下载区间不匹配，请重新下载")
            }
            return size
        }
    }
}
