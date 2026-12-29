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

import kotlinx.coroutines.Job
import okcronet.http.Request
import okcronet.http.Response
import okcronet.upload.UploadReaderFactory
import okio.AsyncTimeout
import okio.Timeout
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class RealCall(
    internal val client: CronetClient,
    private val request: Request
) : Call {
    private enum class State { ACTIVE, USER, TIMEOUT, FINISHED }

    private val lifecycle = Any()
    private val network = CallCronetInterceptor(client)
    private val dispatcher = client.dispatcher
    private val uploadClaimed = AtomicBoolean()
    private val timeout = object : AsyncTimeout() {
        override fun timedOut() {
            cancel(State.TIMEOUT)
        }
    }.apply { timeout(client.callTimeoutMillis, TimeUnit.MILLISECONDS) }

    @Volatile
    private var state = State.ACTIVE

    // A streaming read can be suspended waiting for a worker before it touches
    // the network source. Cancel only that read, never the caller's coroutine.
    @Volatile
    internal var streamReadJob: Job? = null

    // Interceptors can change the method or call proceed() more than once before any response.
    @Volatile
    internal var hasNonGetExchange = false

    @Volatile
    override var isExecuted = false
        private set

    internal var effectiveDeadlineNanos: Long? = null
        private set

    override val isCanceled: Boolean
        get() = when (state) {
            State.USER, State.TIMEOUT -> true
            else -> false
        }

    override fun request(): Request = request

    override fun timeout(): Timeout = timeout

    override fun clone(): Call = RealCall(client, request)

    private fun start() = synchronized(lifecycle) {
        check(!isExecuted) { "Already Executed" }
        isExecuted = true
        if (state != State.ACTIVE) return@synchronized
        val now = System.nanoTime()
        val duration = timeout.timeoutNanos()
        val deadline = if (timeout.hasDeadline()) timeout.deadlineNanoTime() else null
        // Compare relative durations because the monotonic clock can wrap.
        effectiveDeadlineNanos = when {
            duration == 0L -> deadline
            deadline == null -> now + duration
            else -> now + minOf(duration, deadline - now)
        }
        timeout.enter()
    }

    override fun execute(): Response {
        start()
        dispatcher.add(this)
        return try {
            getResponseWithInterceptorChain()
        } finally {
            dispatcher.finished(this)
        }
    }

    override fun enqueue(responseCallback: Callback) {
        start()
        dispatcher.enqueue(AsyncCall(responseCallback))
    }

    override fun cancel() = cancel(State.USER)

    private fun cancel(reason: State) {
        if (!terminate(reason)) return
        if (!isExecuted) releaseUnusedUpload()
        dispatcher.cancelQueued(this)
        network.cancel(checkNotNull(cancellationException()))
        streamReadJob?.cancel()
    }

    private fun expired() = effectiveDeadlineNanos?.let { it - System.nanoTime() <= 0L } == true

    private fun terminate(result: State): Boolean = synchronized(lifecycle) {
        if (state != State.ACTIVE) return false
        // exit() can observe the timeout before the watchdog invokes timedOut().
        val timedOut = isExecuted && timeout.exit()
        state = if (timedOut || expired()) State.TIMEOUT else result
        true
    }

    internal fun cancellationException(): IOException? {
        if (state == State.ACTIVE && expired()) cancel(State.TIMEOUT)
        return when (state) {
            State.USER -> IOException("Request canceled")
            State.TIMEOUT -> CronetTimeoutException(phase = TimeoutPhase.CALL)
            else -> null
        }
    }

    internal fun bodyEnded() {
        terminate(State.FINISHED)
    }

    internal fun claimUpload() {
        uploadClaimed.set(true)
    }

    private fun releaseUnusedUpload() {
        val body = request.body ?: return
        if (uploadClaimed.compareAndSet(false, true)) UploadReaderFactory.closeDescriptors(body)
    }

    private fun getResponseWithInterceptorChain(): Response {
        try {
            cancellationException()?.let { throw it }
            val chain = RealInterceptorChain(this, client.interceptors + network, 0, request)
            val response = chain.proceed(request)
            if (network.finishChain()) terminate(State.FINISHED)
            cancellationException()?.let {
                response.close()
                throw it
            }
            return response
        } catch (failure: Throwable) {
            terminate(State.FINISHED)
            // An interceptor may throw after proceed() without returning the response.
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            val error = cancellationException() ?: when (failure) {
                is InterruptedException -> InterruptedIOException("Request interrupted").apply { initCause(failure) }
                else -> failure
            }
            network.cancel(error as? IOException ?: IOException(error))
            throw error
        } finally {
            releaseUnusedUpload()
        }
    }

    internal inner class AsyncCall(private val callback: Callback) : Runnable {
        val call: RealCall get() = this@RealCall
        val host: String get() = request.url.host
        private val taskStarted = AtomicBoolean()

        fun notifyCanceled() {
            releaseUnusedUpload()
            callback.onFailure(call, checkNotNull(cancellationException()))
        }

        fun executeOn(executor: Executor) {
            try {
                executor.execute(this)
            } catch (e: RejectedExecutionException) {
                // A caller-provided executor can run a throwing callback inline.
                if (taskStarted.get()) throw e
                try {
                    terminate(State.FINISHED)
                    releaseUnusedUpload()
                    val error = cancellationException() ?: IOException("Callback executor rejected request", e)
                    callback.onFailure(call, error)
                } finally {
                    dispatcher.finished(this)
                }
            }
        }

        override fun run() {
            taskStarted.set(true)
            try {
                val response = try {
                    getResponseWithInterceptorChain()
                } catch (e: Exception) {
                    callback.onFailure(call, e as? IOException ?: IOException(e))
                    return
                }
                // Once delivered, a consumer exception cannot turn into a second callback.
                try {
                    callback.onResponse(call, response)
                } catch (_: IOException) {
                    response.close()
                } catch (e: Throwable) {
                    response.close()
                    throw e
                }
            } finally {
                dispatcher.finished(this)
            }
        }
    }
}
