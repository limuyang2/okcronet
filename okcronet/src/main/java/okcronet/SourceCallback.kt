/*
 * MIT License
 *
 * Copyright (c) 2023 LiMuYang
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package okcronet

import okcronet.download.CronetResponseSource
import okcronet.http.Cookie
import okcronet.http.CookieJar
import okcronet.http.Headers
import okcronet.http.HttpUrl.Companion.toHttpUrl
import okcronet.transfer.TransferProgressDispatcher
import okio.*
import org.chromium.net.CronetException
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.ProtocolException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import java.util.logging.Logger
import kotlin.concurrent.withLock

/** Adapts a Cronet request to a single-consumer Okio source. */
open class SourceCallback(
    private val readTimeoutMillis: Long,
    private val cookieJar: CookieJar?,
    private val isFollowRedirect: Boolean
) : UrlRequest.Callback() {
    constructor(readTimeoutMillis: Long) : this(readTimeoutMillis, null, true)
    constructor(readTimeoutMillis: Long, cookieJar: CookieJar?) : this(readTimeoutMillis, cookieJar, true)

    init {
        require(readTimeoutMillis >= 0)
    }

    @Volatile
    private var bodySource: CronetResponseSource? = null
    private var redirectResponse = false
    private var terminalBeforeHeaders = false
    private var boundRequest: UrlRequest? = null
    @Volatile
    private var cookieSave: FutureTask<Unit>? = null

    internal var requestMethod: String? = null
    internal var managedRedirects = false
    internal var redirectLocation: String? = null
        private set
    internal var deadlineNanos: Long? = null
    internal var call: RealCall? = null
    private var uploadPending: UploadWait? = null
    internal val bufferedSource by lazy { source.buffer() }

    internal fun waitForUpload(timeoutMillis: Long): (Boolean) -> Unit =
        UploadWait(timeoutMillis).also { uploadPending = it }::progress

    // Cronet can rewind an upload after we have already started waiting for headers.
    private inner class UploadWait(private val writeTimeoutMillis: Long) {
        private val lock = ReentrantLock()
        private val changed = lock.newCondition()
        private var supplied = false
        private var since = System.nanoTime()

        fun progress(complete: Boolean) = lock.withLock {
            since = System.nanoTime()
            if (supplied != complete) {
                supplied = complete
                changed.signalAll()
            }
        }

        fun published() = lock.withLock { changed.signalAll() }

        fun await(future: Future<*>) = lock.withLock {
            while (!future.isDone) {
                val limit = if (supplied) readTimeoutMillis else writeTimeoutMillis
                val wait = remainingNanos(limit, deadlineNanos, since)
                if (wait <= 0L) {
                    if (!supplied) throw UploadTimeout()
                    throw TimeoutException()
                }
                changed.awaitNanos(wait)
            }
        }
    }

    private class UploadTimeout : TimeoutException()

    internal var progress: TransferProgressDispatcher? = null
    internal var onBodyEnd: (() -> Unit)? = null
    internal var responseLength = -1L
        private set

    private val sourceResult = CompletableFutureCompat<Source>()
    private val infoResult = CompletableFutureCompat<UrlResponseInfo>()
    val sourceFuture: Future<Source> get() = sourceResult
    val urlResponseInfoFuture: Future<UrlResponseInfo> get() = infoResult

    /** Available once response headers have been received. */
    val downloadControl: DownloadControl? get() = bodySource

    val source: Source
        @Throws(IOException::class)
        get() = await(sourceFuture)

    val urlResponseInfo: UrlResponseInfo
        @Throws(IOException::class)
        get() = await(urlResponseInfoFuture)

    val code: Int get() = urlResponseInfo.httpStatusCode

    val message: String get() = urlResponseInfo.httpStatusText

    fun isSuccess() = code in 200..299

    private fun <T> await(future: Future<T>): T {
        try {
            uploadPending?.await(future)
            return future.get(remainingNanos(readTimeoutMillis, deadlineNanos), TimeUnit.NANOSECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            val interrupted = InterruptedIOException("Interrupted waiting for response headers")
            interrupted.initCause(e)
            abort(interrupted)
            throw interrupted
        } catch (e: TimeoutException) {
            val phase = if (e is UploadTimeout) TimeoutPhase.WRITE else TimeoutPhase.RESPONSE_HEADERS
            val timeout = call?.cancellationException() ?: CronetTimeoutException(phase = phase).apply { initCause(e) }
            abort(timeout)
            throw timeout
        } catch (e: ExecutionException) {
            throw (e.cause as? IOException ?: IOException(e.cause ?: e))
        }
    }

    override fun onRedirectReceived(
        urlRequest: UrlRequest, urlResponseInfo: UrlResponseInfo, nextUrl: String
    ) {
        if (isFollowRedirect && !managedRedirects) {
            followStandaloneRedirect(urlRequest, urlResponseInfo)
        } else {
            publish(urlRequest, urlResponseInfo, nextUrl)
            urlRequest.cancel()
        }
    }

    private fun followStandaloneRedirect(urlRequest: UrlRequest, info: UrlResponseInfo) {
        val jar = cookieJar
        val setCookies = info.setCookieHeaderValues()
        if (jar == null || jar === CookieJar.NO_COOKIES || info.wasCached() || setCookies.isEmpty()) {
            urlRequest.followRedirect()
            return
        }
        val task = FutureTask {
            var completed = false
            try {
                saveCookies(jar, info, setCookies)
                completed = true
            } catch (_: Exception) {
                Logger.getLogger("OkCronet").warning("Failed to save redirect cookies")
                completed = true
            } finally {
                cookieSave = null
                if (!completed && failBeforeHeaders(IOException("Failed to save redirect cookies"))) {
                    urlRequest.cancel()
                }
            }
            val canFollow = synchronized(this) { !terminalBeforeHeaders && bodySource == null }
            if (canFollow) urlRequest.followRedirect()
        }
        cookieSave = task
        if (urlResponseInfoFuture.isDone || sourceFuture.isDone) {
            abort(IOException("Response future canceled"))
            return
        }
        try {
            cookieWrites.execute(task)
        } catch (_: RejectedExecutionException) {
            cookieSave = null
            Logger.getLogger("OkCronet").warning("Failed to save redirect cookies")
            urlRequest.followRedirect()
        }
    }

    override fun onResponseStarted(urlRequest: UrlRequest, urlResponseInfo: UrlResponseInfo) {
        try {
            publish(urlRequest, urlResponseInfo)
        } catch (e: IOException) {
            failBeforeHeaders(e)
            urlRequest.cancel()
        }
    }

    private fun publish(request: UrlRequest, info: UrlResponseInfo, nextUrl: String? = null) {
        val redirect = nextUrl != null
        val stream = synchronized(this) {
            if (bodySource != null) return
            if (terminalBeforeHeaders) return@synchronized null
            redirectResponse = redirect
            if (managedRedirects) redirectLocation = nextUrl
            responseLength = if (redirect) 0L else decodedLength(info)
            CronetResponseSource(
                request, readTimeoutMillis, responseLength, redirect,
                if (redirectLocation == null) progress else null, call
            ) { onBodyEnd?.invoke() }.also { source ->
                deadlineNanos?.let { source.timeout().deadlineNanoTime(it) }
                // Either future may immediately resume a consumer that calls read().
                bodySource = source
            }
        }
        if (stream == null) {
            if (!redirect) request.cancel()
            return
        }
        uploadPending?.progress(complete = true)
        val jar = cookieJar
        val setCookies = info.setCookieHeaderValues()
        if (jar == null || jar === CookieJar.NO_COOKIES || info.wasCached() || setCookies.isEmpty()) {
            publishFutures(stream, info)
            return
        }

        fun afterSave(error: Throwable?) {
            cookieSave = null
            if (error != null) {
                if (redirectLocation != null) {
                    abort(IOException("Failed to save redirect cookies", error))
                    return
                }
                Logger.getLogger("OkCronet").warning("Failed to save response cookies")
            }
            publishFutures(stream, info)
        }

        val task = FutureTask {
            try {
                saveCookies(jar, info, setCookies)
                afterSave(null)
            } catch (e: Exception) {
                afterSave(e)
            } catch (e: Error) {
                afterSave(e)
                throw e
            }
        }
        cookieSave = task
        if (urlResponseInfoFuture.isDone || sourceFuture.isDone) {
            abort(IOException("Response future canceled"))
            return
        }
        try {
            cookieWrites.execute(task)
        } catch (e: RejectedExecutionException) {
            afterSave(e)
        }
    }

    private fun publishFutures(stream: CronetResponseSource, info: UrlResponseInfo) {
        val hasSource = sourceResult.complete(stream)
        val hasInfo = infoResult.complete(info)
        uploadPending?.published()
        if (!hasSource || !hasInfo) stream.cancel(IOException("Response future canceled"))
    }

    private fun decodedLength(info: UrlResponseInfo): Long {
        val code = info.httpStatusCode
        if (requestMethod == "HEAD" || code == 304 || code in 100..199) return 0L
        val length = info.headerValues("Content-Length").lastOrNull()?.toLongOrNull() ?: -1L
        if (code == 204 || code == 205) {
            if (length > 0) throw ProtocolException("HTTP $code had non-zero Content-Length: $length")
            return 0L
        }
        // Cronet can return decoded bytes together with the encoded Content-Length.
        if (info.headerValues("Content-Encoding").any { !it.trim().equals("identity", true) }) {
            return -1L
        }
        return length.coerceAtLeast(-1L)
    }

    private fun saveCookies(jar: CookieJar, info: UrlResponseInfo, setCookies: List<String>) {
        val url = info.url.toHttpUrl()
        val headers = Headers.Builder()
        for (value in setCookies) headers.addUnsafeNonAscii("Set-Cookie", value)
        val cookies = Cookie.parseAll(url, headers.build())
        if (cookies.isNotEmpty()) jar.save(url, cookies)
    }

    override fun onReadCompleted(
        urlRequest: UrlRequest, urlResponseInfo: UrlResponseInfo, byteBuffer: ByteBuffer
    ) {
        bodySource?.completed(byteBuffer)
    }

    override fun onSucceeded(urlRequest: UrlRequest, urlResponseInfo: UrlResponseInfo) {
        bodySource?.networkFinished()
    }

    override fun onFailed(
        urlRequest: UrlRequest, urlResponseInfo: UrlResponseInfo?, e: CronetException
    ) {
        if (!failBeforeHeaders(e) && !redirectResponse) bodySource?.networkFinished(e)
    }

    override fun onCanceled(urlRequest: UrlRequest, responseInfo: UrlResponseInfo?) {
        val error = IOException("Request canceled")
        if (!failBeforeHeaders(error) && !redirectResponse) {
            failWaitingConsumers(error)
            bodySource?.networkCanceled()
        }
    }

    @Synchronized
    internal fun bind(request: UrlRequest) {
        boundRequest = request
    }

    @Synchronized
    private fun failBeforeHeaders(error: IOException): Boolean {
        if (bodySource != null) return false
        if (!terminalBeforeHeaders) {
            terminalBeforeHeaders = true
            failWaitingConsumers(error)
            onBodyEnd?.invoke()
        }
        return true
    }

    private fun failWaitingConsumers(error: IOException) {
        if (!sourceResult.isDone) sourceResult.completeExceptionally(error)
        if (!infoResult.isDone) infoResult.completeExceptionally(error)
        uploadPending?.published()
        cookieSave?.let {
            it.cancel(true)
            cookieWrites.remove(it)
        }
    }

    internal fun abort(error: IOException) {
        val pending = synchronized(this) {
            if (terminalBeforeHeaders) return
            if (failBeforeHeaders(error)) boundRequest else null
        }
        if (pending != null) {
            pending.cancel()
        } else {
            failWaitingConsumers(error)
            bodySource?.cancel(error)
        }
    }

    companion object {
        /**
         * 扩展方法
         * 获取结果，并写入到 BufferedSink
         */
        fun SourceCallback.writeTo(bufferedSink: BufferedSink) =
            bufferedSink.use { sink ->
                bufferedSource.use { s ->
                    sink.writeAll(s).apply {
                        sink.flush()
                    }
                }
            }

        /**
         * 扩展方法
         * 获取结果，并写入到 OutputStream
         */
        fun SourceCallback.writeTo(outputStream: OutputStream) =
            writeTo(outputStream.sink().buffer())

        /**
         * 扩展方法
         * 获取结果，并写入到 File
         */
        fun SourceCallback.writeTo(file: File) = writeTo(file.sink().buffer())


        /**
         * 扩展方法
         * 获取 String 类型的结果
         */
        fun SourceCallback.string(): String {
            return bufferedSource.use { it.readString(getCharsetFromHeaders(urlResponseInfo)) }
        }

        private fun getCharsetFromHeaders(info: UrlResponseInfo): Charset {
            // Header 中获取 Content-Type，查找编码类型
            info.allHeaders["Content-Type"]?.forEach {
                it.split(";").forEach { type ->
                    if (type.trim().startsWith("charset", true)) {
                        type.split("=").lastOrNull()?.let { c ->
                            return Charset.forName(c.trim())
                        }
                    }
                }
            }

            return Charset.defaultCharset()
        }
    }
}

internal fun UrlResponseInfo.headerValues(name: String): List<String> =
    allHeaders[name] ?: allHeaders.entries.firstOrNull { it.key.equals(name, true) }?.value.orEmpty()

internal fun UrlResponseInfo.setCookieHeaderValues(): List<String> =
    allHeadersAsList.mapNotNull { if (it.key.equals("Set-Cookie", ignoreCase = true)) it.value else null }
