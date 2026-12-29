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

import okcronet.http.CookieJar
import okcronet.http.Headers
import okcronet.http.PublicSuffixDatabase
import okcronet.http.Request
import okcronet.http.Response
import okcronet.http.cookieHeader
import okcronet.upload.CallUpload
import okcronet.upload.UploadProgressConfig
import okcronet.upload.UploadProgressDispatcher
import okcronet.upload.UploadReaderFactory
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference


class CallCronetInterceptor(private val client: CronetClient) : Interceptor {

    @Volatile
    var urlRequest: UrlRequest? = null

    private val jar = client.cookieJar?.takeUnless { it === CookieJar.NO_COOKIES }
    private val activeUpload = AtomicReference<CallUpload?>()
    private val pendingTask = AtomicReference<FutureTask<*>?>()
    private val downloads = mutableSetOf<SourceCallback>()
    private var chainFinished = false
    private var progressConfig: UploadProgressConfig? = null
    @Volatile
    private var progress: UploadProgressDispatcher? = null

    internal fun cancel() = cancel(IOException("Request canceled"))

    internal fun cancel(reason: IOException) {
        // abort stores the reason before cancel() can synchronously invoke onCanceled.
        val pending = synchronized(downloads) { downloads.toList() }
        pending.forEach { it.abort(reason) }
        pendingTask.get()?.cancel(true)
        activeUpload.get()?.cancel()
        progress?.cancel()
    }

    // A closed redirect or an earlier proceed() may be followed by another download.
    internal fun finishChain(): Boolean = synchronized(downloads) {
        chainFinished = true
        downloads.isEmpty()
    }

    private val Call.deadlineNanos: Long?
        get() = if (this is RealCall) effectiveDeadlineNanos else timeout().run {
            if (hasDeadline()) deadlineNanoTime() else null
        }

    private fun Call.checkCanceled() {
        if (this is RealCall) {
            cancellationException()?.let { throw it }
        } else if (isCanceled) {
            throw IOException("Request canceled")
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val call = chain.call()
        call.checkCanceled()
        val realChain = chain as? RealInterceptorChain
        val readTimeoutMillis = realChain?.readTimeoutMillis() ?: client.readTimeoutMillis
        val writeTimeoutMillis = realChain?.writeTimeoutMillis() ?: client.writeTimeoutMillis
        val original = chain.request()
        if (call is RealCall && original.method != "GET") call.hasNonGetExchange = true
        val upload = original.body?.let { body ->
            val length = original.header("Content-Length")?.toLongOrNull() ?: -1L
            val config = original.tag(UploadProgressConfig::class)
            if (config !== progressConfig) {
                progressConfig = config
                progress = config?.let { UploadProgressDispatcher(call, it) }
            }
            (call as? RealCall)?.claimUpload()
            CallUpload(UploadReaderFactory.open(body, writeTimeoutMillis, length)).also {
                it.onClosed = { activeUpload.compareAndSet(it, null) }
            }
        }
        activeUpload.set(upload)
        return try {
            execute(call, original, upload, readTimeoutMillis, writeTimeoutMillis)
        } catch (failure: Throwable) {
            if (call.isCanceled) {
                upload?.cancel()
            } else {
                upload?.closeAfterFailure(failure)
            }
            throw failure
        }
    }

    private fun execute(
        call: Call,
        original: Request,
        upload: CallUpload?,
        readTimeoutMillis: Long,
        writeTimeoutMillis: Long
    ): Response {
        val managed = client.isFollowRedirect && (jar != null || original.header("Cookie") != null ||
            original.header("Authorization") != null || original.header("Proxy-Authorization") != null)
        var request = original
        val redirects = mutableListOf<String>()
        var received = 0L
        while (true) {
            val headers = requestHeaders(call, request, readTimeoutMillis)
            val callback = ResponseCallback(original, readTimeoutMillis, jar, client.isFollowRedirect)
            callback.managedRedirects = managed
            callback.requestMethod = request.method
            val hopUpload = if (request.body != null) upload else null
            val response = executeHop(call, request, headers, callback, hopUpload, writeTimeoutMillis)
            val location = callback.redirectLocation
            if (location == null) {
                hopUpload?.transferToFinalHop()
                if (redirects.isEmpty()) return response
                val info = RedirectInfo(response.urlResponseInfo, redirects, received)
                return response.newBuilder().urlResponseInfo(info).build()
            }
            response.use {
                if (redirects.size >= 20) throw ProtocolException("Too many redirects")
                redirects += it.url
                received += it.receivedByteCount
                request = request.redirect(it.code, location)
            }
            if (hopUpload != null) {
                if (request.body == null) {
                    hopUpload.close()
                } else {
                    hopUpload.rewind(writeTimeoutMillis, call.deadlineNanos)
                }
            }
        }
    }

    private fun requestHeaders(call: Call, request: Request, readTimeoutMillis: Long): Headers {
        val store = jar ?: return request.headers
        return await(call, cookieReads, readTimeoutMillis) {
            val loaded = store.load(request.url)
            val now = System.currentTimeMillis()
            val cookies = loaded.filter {
                it.expiresAt > now && it.matches(request.url) &&
                    (it.hostOnly || PublicSuffixDatabase.get().getEffectiveTldPlusOne(it.domain) != null)
            }
            if (cookies.isEmpty()) request.headers
            else request.headers.newBuilder().set("Cookie", cookieHeader(cookies)).build()
        }
    }

    private fun <T> await(call: Call, executor: Executor, readTimeoutMillis: Long, block: () -> T): T {
        val task = FutureTask(block)
        pendingTask.set(task)
        try {
            call.checkCanceled()
            executor.execute(task)
            return task.get(remainingNanos(readTimeoutMillis, call.deadlineNanos), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            call.checkCanceled()
            throw CronetTimeoutException("Cookie load timed out", TimeoutPhase.RESPONSE_HEADERS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Request interrupted").apply { initCause(e) }
        } catch (e: ExecutionException) {
            throw (e.cause as? IOException ?: IOException("Request preparation failed", e.cause))
        } catch (e: CancellationException) {
            throw IOException("Request canceled", e)
        } catch (e: RejectedExecutionException) {
            throw IOException("Request preparation rejected", e)
        } finally {
            pendingTask.compareAndSet(task, null)
            task.cancel(true)
            if (task.isCancelled && executor is ThreadPoolExecutor) executor.remove(task)
        }
    }

    private fun executeHop(
        call: Call,
        request: Request,
        headers: Headers,
        callback: ResponseCallback,
        hopUpload: CallUpload?,
        writeTimeoutMillis: Long
    ): Response {
        val upload = hopUpload?.provider()
        callback.deadlineNanos = call.deadlineNanos
        callback.call = call as? RealCall
        callback.progress = request.tag(DownloadProgressConfig::class)?.dispatcher(call)
        callback.onBodyEnd = {
            val finished = synchronized(downloads) {
                downloads.remove(callback)
                chainFinished && downloads.isEmpty()
            }
            // An interceptor may close this body and proceed again before the chain returns.
            // Only managed redirects need this upload to survive closing this response.
            if (callback.redirectLocation == null && callback.downloadControl != null) hopUpload?.cancel()
            if (finished) (call as? RealCall)?.bodyEnded()
            client.dispatcher.released(callback)
        }
        client.dispatcher.track(callback, call)
        synchronized(downloads) { downloads.add(callback) }
        try {
            call.checkCanceled()
            val urlRequestBuilder = newRequestBuilder(request, callback, headers)
            if (upload != null) {
                upload.onProgress = callback.waitForUpload(writeTimeoutMillis)
                upload.onTimeout = callback::abort
                progress?.let(upload::observe)
                urlRequestBuilder.setUploadDataProvider(upload, upload.executor)
            }
            val activeRequest = urlRequestBuilder.build()
            callback.bind(activeRequest)
            urlRequest = activeRequest
            call.checkCanceled()
            activeRequest.start()
            // Cronet ignores cancellation before start(). Cover a concurrent cancel().
            if (call.isCanceled) {
                callback.abort((call as? RealCall)?.cancellationException() ?: IOException("Request canceled"))
                if (!activeRequest.isDone) activeRequest.cancel()
            } else {
                upload?.onRequestStarted()
            }
            val response = callback.response
            call.checkCanceled()
            if (callback.redirectLocation != null) upload?.close()
            return response
        } catch (failure: Throwable) {
            callback.abort(failure as? IOException ?: IOException(failure))
            upload?.closeAfterFailure(failure)
            throw failure
        }
    }

    private fun newRequestBuilder(
        request: Request,
        callback: ResponseCallback,
        headers: Headers
    ): UrlRequest.Builder {
        val urlRequestBuilder: UrlRequest.Builder = client.cronetEngine.newUrlRequestBuilder(
            request.url.toString(),
            callback,
            DirectExecutor.INSTANCE
        ).allowDirectExecutor()
            .setPriority(request.priority)
            .setHttpMethod(request.method)
            .addRequestAnnotation(AnnotationRequestInfo(request.method, request.priority))
            .setRequestFinishedListener(client.requestFinishedInfoListener)

        client.trafficStatsTag?.let {
            urlRequestBuilder.setTrafficStatsTag(it)
        }

        client.networkHandle?.let {
            urlRequestBuilder.bindToNetwork(it)
        }

        client.annotationList?.forEach {
            urlRequestBuilder.addRequestAnnotation(it)
        }

        if (request.disableCache) {
            urlRequestBuilder.disableCache()
        }

        for (i in 0 until headers.size) {
            urlRequestBuilder.addHeader(headers.name(i), headers.value(i))
        }

        return urlRequestBuilder
    }
}

private class RedirectInfo(
    private val final: UrlResponseInfo,
    redirects: List<String>,
    private val priorBytes: Long
) : UrlResponseInfo() {
    private val chain = Collections.unmodifiableList(redirects + final.urlChain)

    override fun getUrlChain() = chain
    override fun getReceivedByteCount() = priorBytes + final.receivedByteCount
    override fun getUrl() = final.url
    override fun getHttpStatusCode() = final.httpStatusCode
    override fun getHttpStatusText() = final.httpStatusText
    override fun getAllHeaders() = final.allHeaders
    override fun getAllHeadersAsList() = final.allHeadersAsList
    override fun wasCached() = final.wasCached()
    override fun getNegotiatedProtocol() = final.negotiatedProtocol
    override fun getProxyServer() = final.proxyServer
}
