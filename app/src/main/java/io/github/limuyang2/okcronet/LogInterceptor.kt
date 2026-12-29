package io.github.limuyang2.okcronet

import android.util.Log
import io.github.limuyang2.okcronet.demo.HeaderPair
import io.github.limuyang2.okcronet.demo.RequestLogEntry
import okcronet.Interceptor
import okcronet.http.Headers
import okcronet.http.HttpUrl.Companion.toHttpUrlOrNull
import okcronet.http.Response
import okcronet.logging.HttpLoggingInterceptor
import okcronet.logging.HttpLoggingInterceptor.Companion.logUrl
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicLong

/** Logs HTTP exchanges to Logcat and optionally forwards structured snapshots to the UI. */
class LogInterceptor(
    private val previewByteLimit: Long = 64L * 1024,
    private val onCaptured: ((RequestLogEntry) -> Unit)? = null,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val requestParameter = response.request
        val responseInfo = response.urlResponseInfo

        val url = response.url.toHttpUrlOrNull()?.logUrl() ?: requestParameter.url.logUrl()
        val mime = response.header("Content-Type")?.substringBefore(';')?.trim()
        val bodyPreview = when {
            mime.equals("text/event-stream", ignoreCase = true) -> "(事件流，已跳过正文预览)"
            previewByteLimit <= 0L || response.body == null -> "(已跳过正文预览)"
            else -> try {
                HttpLoggingInterceptor.responsePreview(response, previewByteLimit).orEmpty()
            } catch (failure: InterruptedIOException) {
                response.body.use { throw failure }
            } catch (_: Exception) {
                ""
            }
        }

        val requestHeaders = logHeaders(requestParameter.headers)
        val responseHeaders = logHeaders(response.headers)

        val logText = buildString {
            append("Request [${requestParameter.method}] $url\n")
            requestHeaders.forEach { append("  ${it.name}: ${it.value}\n") }
            append("Response ${responseInfo.httpStatusCode} ${responseInfo.httpStatusText} ")
            append("(protocol=${responseInfo.negotiatedProtocol}, cached=${responseInfo.wasCached()})\n")
            responseHeaders.forEach { append("  ${it.name}: ${it.value}\n") }
            if (bodyPreview.isNotEmpty()) {
                append("Body: ${bodyPreview.take(2048)}\n")
            }
        }
        Log.d(TAG, logText)

        onCaptured?.invoke(
            RequestLogEntry(
                id = idGenerator.incrementAndGet(),
                timestampMillis = System.currentTimeMillis(),
                method = requestParameter.method,
                url = url,
                statusCode = responseInfo.httpStatusCode,
                statusMessage = responseInfo.httpStatusText,
                protocol = responseInfo.negotiatedProtocol.orEmpty().ifBlank { "unknown" },
                wasCached = responseInfo.wasCached(),
                requestHeaders = requestHeaders,
                responseHeaders = responseHeaders,
                bodyPreview = bodyPreview.take(4096),
            )
        )

        return response
    }

    companion object {
        private const val TAG = "OkCronetDemo"
        private val idGenerator = AtomicLong(0L)
        private val redactor = HttpLoggingInterceptor().apply { redactHeader("X-Api-Key") }

        fun logHeaders(headers: Headers) =
            redactor.redactedHeaders(headers).map { HeaderPair(it.first, it.second) }
    }
}
