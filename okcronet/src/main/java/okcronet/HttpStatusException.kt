package okcronet

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import okcronet.coroutines.checkStreamActive
import okcronet.http.Response
import okio.Buffer
import okio.ByteString
import java.io.IOException
import java.net.ProtocolException

/** A rejected HTTP status. The exception never owns the live response body. */
class HttpStatusException internal constructor(
    response: Response,
    val errorBodyPreview: ByteString?
) : ProtocolException("HTTP ${response.code} ${response.message}".trimEnd()) {
    val code = response.code
    val headers = response.headers
    val url = response.url
    val requestId = response.header("X-Request-ID")
    val retryAfterMillis = response.retryAfterMillis()
}

internal class ErrorBodyPreview(val maxBytes: Int, val timeoutMillis: Long)

internal suspend fun Call.throwHttpStatus(response: Response): Nothing {
    val config = response.request.tag(ErrorBodyPreview::class)
    val body = response.body
    val preview = if (config == null || body == null) null else {
        val bytes = Buffer()
        // This body is being discarded. Preserve the available prefix even if the
        // server leaves the error stream open, without replacing the HTTP error.
        try {
            withTimeoutOrNull(config.timeoutMillis) {
                runInterruptible(Dispatchers.IO) {
                    val source = body.source()
                    while (bytes.size < config.maxBytes) {
                        if (source.read(bytes, config.maxBytes - bytes.size) == -1L) break
                    }
                }
            }
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
        }
        bytes.readByteString()
    }
    checkStreamActive()
    throw HttpStatusException(response, preview)
}
