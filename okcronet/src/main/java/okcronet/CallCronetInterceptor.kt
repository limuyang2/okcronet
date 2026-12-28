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

import okcronet.http.Cookie
import okcronet.http.Request
import okcronet.http.Response
import okcronet.upload.ReaderUploadDataProvider
import okcronet.upload.UploadProgressConfig
import okcronet.upload.UploadProgressDispatcher
import okcronet.upload.UploadReaderFactory
import org.chromium.net.UrlRequest
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference


class CallCronetInterceptor(private val client: CronetClient) : Interceptor {

    @Volatile
    var urlRequest: UrlRequest? = null

    private val activeUpload = AtomicReference<ReaderUploadDataProvider?>()
    private val downloads = mutableSetOf<SourceCallback>()
    private var progressConfig: UploadProgressConfig? = null
    @Volatile
    private var progress: UploadProgressDispatcher? = null

    internal fun cancel() {
        activeUpload.get()?.cancel()
        progress?.cancel()
        val pending = synchronized(downloads) { downloads.toList() }
        pending.forEach { it.abort(IOException("Request canceled")) }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()

        val upload = request.body?.let { body ->
            val expectedLength = request.header("Content-Length")?.toLongOrNull() ?: -1L
            UploadReaderFactory.create(body, client.writeTimeoutMillis, expectedLength)
        }
        val callback = ResponseCallback(
            request, client.readTimeoutMillis, client.cookieJar, client.isFollowRedirect
        )
        val call = chain.call()
        if (call.timeout().hasDeadline()) callback.deadlineNanos = call.timeout().deadlineNanoTime()
        callback.progress = request.tag(DownloadProgressConfig::class)?.dispatcher(call)
        callback.onBodyEnd = {
            synchronized(downloads) { downloads.remove(callback) }
            client.dispatcher.released(callback)
        }
        client.dispatcher.track(callback, call)
        synchronized(downloads) { downloads.add(callback) }
        try {
            if (upload != null) {
                upload.onBodySupplied = callback.waitForUpload()
                upload.onClosed = { activeUpload.compareAndSet(upload, null) }
                activeUpload.set(upload)
            }
            if (chain.call().isCanceled) throw IOException("This request is canceled")
            val urlRequestBuilder = newRequestBuilder(request, callback)
            if (upload != null) {
                val config = request.tag(UploadProgressConfig::class)
                if (config !== progressConfig) {
                    progressConfig = config
                    progress = config?.let { UploadProgressDispatcher(chain.call(), it) }
                }
                progress?.let(upload::observe)
                urlRequestBuilder.setUploadDataProvider(upload, upload.executor)
            }
            val activeRequest = urlRequestBuilder.build()
            callback.bind(activeRequest)
            urlRequest = activeRequest
            if (chain.call().isCanceled) throw IOException("This request is canceled")
            activeRequest.start()
            // Cronet ignores cancellation before start(). Cover a concurrent cancel().
            if (chain.call().isCanceled) {
                activeRequest.cancel()
            } else {
                upload?.onRequestStarted()
            }
            return callback.response
        } catch (failure: Throwable) {
            // Cronet may defer provider.close() until read() returns. Wake a pending
            // pipe read even when the producer has no timeout and hasn't written yet.
            callback.abort(failure as? IOException ?: IOException(failure))
            upload?.closeAfterFailure(failure)
            throw failure
        }
    }

    private fun newRequestBuilder(request: Request, callback: ResponseCallback): UrlRequest.Builder {
        val urlRequestBuilder: UrlRequest.Builder = client.cronetEngine.newUrlRequestBuilder(
            request.url.toString(),
            callback,
            DirectExecutor.INSTANCE
        ).allowDirectExecutor()
            .setPriority(request.priority)
            .setHttpMethod(request.method)
            .addRequestAnnotation(AnnotationRequestInfo(request.method, request.priority))
            .setRequestFinishedListener(client.requestFinishedInfoListener)

        client.networkHandle?.let {
            urlRequestBuilder.bindToNetwork(it)
        }

        client.annotationList?.forEach {
            urlRequestBuilder.addRequestAnnotation(it)
        }

        if (request.disableCache) {
            urlRequestBuilder.disableCache()
        }

        var headers = request.headers

        // 添加 cookie
        client.cookieJar?.let {
            // 设置 cookie
            val cookies: List<Cookie> = it.load(request.url)
            if (cookies.isNotEmpty()) {
                val stringBuilder = StringBuilder()
                for (cookie in cookies) {
                    stringBuilder.append(cookie.toString()).append(";")
                }
                if (stringBuilder.isNotEmpty()) {
                    headers = headers.newBuilder().add("Cookie", stringBuilder.toString()).build()
                }
            }
        }

        // 最后设置给 Cronet UrlRequest
        val s = headers.size
        for (i in 0 until s) {
            urlRequestBuilder.addHeader(headers.name(i), headers.value(i))
        }

        return urlRequestBuilder
    }
}
