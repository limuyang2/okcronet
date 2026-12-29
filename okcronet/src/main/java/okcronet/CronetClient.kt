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

import android.os.Build
import androidx.annotation.RequiresApi
import okcronet.http.CookieJar
import okcronet.http.Request
import org.chromium.net.CronetEngine
import org.chromium.net.RequestFinishedInfo
import java.util.Collections
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import kotlin.reflect.KClass

/**
 * @author 李沐阳
 * @date 2023/2/22
 * @description
 */
class CronetClient private constructor(
    val cronetEngine: CronetEngine,
    val readTimeoutMillis: Long,
    val writeTimeoutMillis: Long,
    val callTimeoutMillis: Long,
    val cookieJar: CookieJar?,
    val isFollowRedirect: Boolean,
    val interceptors: List<Interceptor>,
    /**
     * 请求结束信息的监听.
     * Listener on the request finished message.
     */
    val requestFinishedInfoListener: RequestFinishedInfo.Listener?,
    val networkHandle: Long?,
    val trafficStatsTag: Int?,
    val annotationList: List<Any>?,
    val dispatcher: Dispatcher
) : Call.Factory {

    /** Runs asynchronous calls and their callbacks. Queued cancellations use separate workers. */
    val responseCallbackExecutor: Executor get() = dispatcher.executorService

    override fun newCall(request: Request): Call = RealCall(this, request)

    /** Copies the configuration, sharing the engine and, by default, the dispatcher and cancelAll(). */
    fun newBuilder(): Builder = Builder(this)

    /** Cancels queued and running calls, open downloads and SSE subscriptions, including backoff. */
    fun cancelAll() {
        dispatcher.cancelAll()
    }

    /** Cancels calls with an equal untyped Request.Builder.tag on this dispatcher. */
    fun cancelAll(tag: Any) {
        dispatcher.cancelMatching { it.tag() == tag }
    }

    /** Cancels calls carrying the given tag key, regardless of the value. */
    fun cancelAllByType(type: KClass<*>) {
        dispatcher.cancelMatching { type in it.tags }
    }

    fun cancelAllByType(type: Class<*>) = cancelAllByType(type.kotlin)

    @JvmName("cancelAllByType")
    inline fun <reified T : Any> cancelAll() = cancelAllByType(T::class)

    class Builder(private val cronetEngine: CronetEngine) {
        private var readTimeoutMillis: Long = 5_000L
        private var writeTimeoutMillis: Long = 5_000L

        private var callTimeoutMillis: Long = 0L
        private var dispatcher: Dispatcher? = null
        private var inheritedDispatcher: Dispatcher? = null
        private var callbackExecutorService: ExecutorService? = null
        private var cookieJar: CookieJar? = null
        private var isFollowRedirect: Boolean = true

        private val interceptors: MutableList<Interceptor> = ArrayList()

        private var requestFinishedInfoListener: RequestFinishedInfo.Listener? = null
        private var networkHandle: Long? = null
        private var trafficStatsTag: Int? = null
        private var annotationList: MutableList<Any>? = null

        internal constructor(client: CronetClient) : this(client.cronetEngine) {
            readTimeoutMillis = client.readTimeoutMillis
            writeTimeoutMillis = client.writeTimeoutMillis
            callTimeoutMillis = client.callTimeoutMillis
            inheritedDispatcher = client.dispatcher
            cookieJar = client.cookieJar
            isFollowRedirect = client.isFollowRedirect
            interceptors.addAll(client.interceptors)
            requestFinishedInfoListener = client.requestFinishedInfoListener
            networkHandle = client.networkHandle
            trafficStatsTag = client.trafficStatsTag
            annotationList = client.annotationList?.let { ArrayList(it) }
        }

        /** Limits cookie loading, response header waits and idle reads. Zero disables the limit. */
        fun setReadTimeoutMillis(readTimeoutMillis: Long): Builder {
            check(readTimeoutMillis >= 0) {
                "Read timeout mustn't be negative!"
            }
            this.readTimeoutMillis = readTimeoutMillis
            return this
        }

        /** Limits upload inactivity and waiting for in-flight reads before rewind. Zero disables the limit. */
        fun setWriteTimeoutMillis(writeTimeoutMillis: Long): Builder {
            check(writeTimeoutMillis >= 0) {
                "Write timeout mustn't be negative!"
            }
            this.writeTimeoutMillis = writeTimeoutMillis
            return this
        }

        /**
         * Set follow redirect.
         * 设置跟随重定向。(默认true)
         * @param bool
         * @return
         */
        fun setFollowRedirect(bool: Boolean): Builder {
            this.isFollowRedirect = bool
            return this
        }

        /** Shares concurrency limits and cancellation across clients using this dispatcher. */
        fun setDispatcher(dispatcher: Dispatcher): Builder = apply {
            this.dispatcher = dispatcher
        }

        /** Creates a dispatcher with this executor in place of any inherited dispatcher. [setDispatcher] wins. */
        fun setCallbackExecutorService(callbackExecutorService: ExecutorService): Builder {
            this.callbackExecutorService = callbackExecutorService
            return this
        }

        /**
         * Total time from enqueue or execute through response body EOF or close, including
         * queueing, cookies, redirects, uploads and pauses. Zero (the default) disables this limit.
         */
        fun setCallTimeoutMillis(callTimeoutMillis: Long): Builder {
            check(callTimeoutMillis >= 0) {
                "Call timeout mustn't be negative!"
            }
            this.callTimeoutMillis = callTimeoutMillis
            return this
        }

        /** Sets the cookie jar, or clears it with null. */
        fun setCookieJar(cookieJar: CookieJar?): Builder {
            this.cookieJar = cookieJar
            return this
        }

        /**
         * Add interceptor.
         *
         * 添加拦截器.
         *
         * @param interceptor
         * @return
         */
        fun addInterceptor(interceptor: Interceptor): Builder {
            interceptors += interceptor
            return this
        }

        /** Edits this builder's interceptor order. Each [build] takes an independent snapshot. */
        fun interceptors(): MutableList<Interceptor> = interceptors

        /**
         * Sets a listener that gets invoked after [org.chromium.net.UrlRequest.Callback.onCanceled],
         * [org.chromium.net.UrlRequest.Callback.onFailed] or
         * [org.chromium.net.UrlRequest.Callback.onSucceeded] return.
         *
         * <p>The listener is invoked  with the request finished info on an
         * [java.util.concurrent.Executor] provided by [RequestFinishedInfo.Listener.getExecutor].
         *
         * 设置在 [org.chromium.net.UrlRequest.Callback.onCanceled] 或
         * [org.chromium.net.UrlRequest.Callback.onFailed] 或
         * [org.chromium.net.UrlRequest.Callback.onSucceeded] 返回之后调用的监听器。
         *
         * <p> 使用请求完成的信息调用监听器
         * [RequestFinishedInfo.Listener.getExecutor] 提供的 [java.util.concurrent.Executor]。
         *
         * @param listener the listener for finished requests.
         * @return the builder to facilitate chaining.
         */
        fun setRequestFinishedInfoListener(listener: RequestFinishedInfo.Listener?): Builder {
            requestFinishedInfoListener = listener
            return this
        }

        /**
         * Binds the request to the specified network handle. Cronet will send this request only
         * using the network associated to this handle. If this network disconnects the request will
         * fail, the exact error will depend on the stage of request processing when the network
         * disconnects.
         *
         * Only available starting from Android Marshmallow.
         *
         * 将请求绑定到指定的网络句柄。Cronet将仅使用与此句柄关联的网络发送此请求。如果此网络断开连接，请求将
         * 失败，确切的错误将取决于网络断开时请求处理的阶段。
         *
         * 仅从 Android M开始可用。
         *
         * @param networkHandle the network handle to bind the request to. Specify
         * [CronetEngine.UNBIND_NETWORK_HANDLE] to unbind.
         * @return the builder to facilitate chaining.
         */
        @RequiresApi(Build.VERSION_CODES.M)
        fun bindToNetwork(networkHandle: Long): Builder {
            this.networkHandle = networkHandle
            return this
        }

        /**
         * Sets the [android.net.TrafficStats] tag used to account socket traffic for requests.
         * Different tags prevent HTTP/2 and QUIC socket sharing. Values in `0xFFFFFF00..0xFFFFFFFF`
         * are reserved by Android.
         */
        fun setTrafficStatsTag(tag: Int): Builder = apply {
            trafficStatsTag = tag
        }

        /** Clears any traffic stats tag, including one copied from the parent client. */
        fun clearTrafficStatsTag(): Builder = apply {
            trafficStatsTag = null
        }

        /**
         * Associates the annotation object with this request. May add more than one. Passed through
         * to a [RequestFinishedInfo.Listener], see [RequestFinishedInfo.getAnnotations].
         *
         * 将annotation对象与此请求关联。可以添加多个。传递到 [RequestFinishedInfo.Listener]，
         * 请参阅 [RequestFinishedInfo.getAnnotations]。
         *
         * @param annotation an object to pass on to the {@link RequestFinishedInfo.Listener} with a
         * {@link RequestFinishedInfo}.
         * @return the builder to facilitate chaining.
         */
        fun addRequestAnnotation(annotation: Any): Builder {
            (annotationList ?: ArrayList<Any>().apply {
                annotationList = this
            }).add(annotation)
            return this
        }

        /** Clears all annotations, including those copied from the parent client. */
        fun clearRequestAnnotations(): Builder = apply {
            annotationList = null
        }

        fun build(): CronetClient {
            return CronetClient(
                cronetEngine,
                readTimeoutMillis,
                writeTimeoutMillis,
                callTimeoutMillis,
                cookieJar,
                isFollowRedirect,
                Collections.unmodifiableList(ArrayList(interceptors)).requireNoNulls(),
                requestFinishedInfoListener,
                networkHandle,
                trafficStatsTag,
                annotationList?.let { Collections.unmodifiableList(ArrayList(it)) },
                dispatcher
                    ?: callbackExecutorService?.let(::Dispatcher)
                    ?: inheritedDispatcher
                    ?: Dispatcher()
            )
        }

        companion object
    }

}
