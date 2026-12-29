package okcronet.logging

import okcronet.ErrorBodyPreview
import okcronet.Interceptor
import okcronet.http.ByteArrayRequestBody
import okcronet.http.ByteStringRequestBody
import okcronet.http.FormBody
import okcronet.http.Headers
import okcronet.http.HttpUrl
import okcronet.http.MediaType
import okcronet.http.MediaType.Companion.toMediaTypeOrNull
import okcronet.http.Request
import okcronet.http.Response
import okcronet.http.isSensitiveHeader
import okio.Buffer
import java.io.InterruptedIOException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit

/** Opt-in HTTP diagnostics. BODY previews only bounded, textual bodies. */
class HttpLoggingInterceptor @JvmOverloads constructor(
    private val logger: Logger = Logger { java.util.logging.Logger.getLogger("OkCronet").info(it) }
) : Interceptor {
    enum class Level { NONE, BASIC, HEADERS, BODY }

    fun interface Logger {
        fun log(message: String)
    }

    @Volatile var level = Level.NONE
    @Volatile var maxBodyBytes = 64L * 1024
        set(value) {
            require(value in 0..Int.MAX_VALUE.toLong())
            field = value
        }

    private val redactions = CopyOnWriteArraySet<String>()

    fun redactHeader(name: String) {
        redactions.add(name)
    }

    /** A copy for structured logs. Original headers are never modified. */
    fun redactedHeaders(headers: Headers): Headers {
        val result = Headers.Builder()
        for ((name, value) in headers) {
            val hidden = isSensitiveHeader(name) || redactions.any { name.equals(it, ignoreCase = true) }
            result.addLenient(name, if (hidden) "██" else value)
        }
        return result.build()
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val detail = level
        val request = chain.request()
        if (detail == Level.NONE) return chain.proceed(request)
        val limit = maxBodyBytes
        log("--> ${request.method} ${request.url.logUrl()}")
        if (detail >= Level.HEADERS) logHeaders(request.headers)
        if (detail == Level.BODY && limit > 0) {
            requestPreview(request, limit.toInt())?.let(::log)
        }
        val start = System.nanoTime()
        val response = try {
            chain.proceed(request)
        } catch (error: Exception) {
            log("<-- HTTP FAILED ${error.javaClass.simpleName} (${elapsed(start)} ms)")
            throw error
        }
        try {
            val protocol = response.negotiatedProtocol.orEmpty().ifBlank { "unknown" }
            log("<-- ${response.code} ${response.message} (${elapsed(start)} ms, $protocol, cached=${response.wasCached})")
            if (detail >= Level.HEADERS) logHeaders(response.headers)
            if (detail == Level.BODY && request.tag(Request.Streaming::class) == null) {
                responsePreview(response, limit)?.let(::log)
            }
        } catch (failure: InterruptedIOException) {
            response.body.use { throw failure }
        } catch (_: Exception) {
            // Logging must not discard the response if optional metadata is unavailable.
        }
        return response
    }

    private fun elapsed(start: Long) = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

    private fun logHeaders(headers: Headers) {
        for ((name, value) in redactedHeaders(headers)) log("$name: $value")
    }

    private fun log(message: String) {
        try {
            logger.log(message)
        } catch (_: Exception) {
            // Isolate custom logging sinks from request execution.
        }
    }

    private fun requestPreview(request: Request, limit: Int): String? {
        val body = request.body ?: return null
        if (body !is ByteArrayRequestBody && body !is ByteStringRequestBody && body !is FormBody) return null
        if (body.isOneShot() || request.header("Content-Encoding") != null) return null
        val type = request.header("Content-Type")?.toMediaTypeOrNull() ?: body.contentType() ?: return null
        if (!type.isText()) return null
        val buffer = Buffer()
        when (body) {
            is ByteArrayRequestBody -> buffer.write(body.bytes, body.offset, minOf(body.byteCount, limit))
            is ByteStringRequestBody -> buffer.write(body.bytes, 0, minOf(body.bytes.size, limit))
            is FormBody -> buffer.write(body.encodedBytes, 0, minOf(body.encodedBytes.size, limit))
        }
        if (buffer.size == 0L) return null
        return buffer.readString(type.charset() ?: Charsets.UTF_8)
    }

    companion object {
        /** Skip user info, query parameters and fragments in diagnostics. */
        @JvmStatic
        fun HttpUrl.logUrl(): String = newBuilder().username("").encodedPassword("")
            .query(null).fragment(null).build().toString()

        /** Skip unbounded and streaming content before attempting a peek. */
        @JvmStatic
        fun responsePreview(response: Response, maxBytes: Long): String? {
            val body = response.body ?: return null
            if (maxBytes <= 0 || response.request.tag(Request.Streaming::class) != null) return null
            if (!response.isSuccessful && response.request.tag(ErrorBodyPreview::class) != null) return null
            val length = body.contentLength()
            if (length <= 0) return null
            val type = body.contentType() ?: return null
            if (!type.isText() || type.subtype in setOf("event-stream", "x-ndjson", "ndjson", "json-seq")) {
                return null
            }
            return response.peekBody(minOf(length, maxBytes, Int.MAX_VALUE.toLong())).string()
        }

        private fun MediaType.isText() = type == "text" || subtype == "json" ||
            subtype.endsWith("+json") || subtype == "xml" || subtype.endsWith("+xml") ||
            subtype == "x-www-form-urlencoded"
    }
}
