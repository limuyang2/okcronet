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
package okcronet.upload

import android.os.Handler
import android.os.Looper
import okcronet.Call
import okcronet.UploadProgress
import okcronet.UploadProgressListener
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

internal class UploadProgressConfig(
    val executor: Executor,
    val intervalMillis: Long,
    val listener: UploadProgressListener
) {
    init {
        require(intervalMillis >= 0L) { "Negative upload progress interval" }
    }

    companion object {
        private val handler by lazy { Handler(Looper.getMainLooper()) }

        fun mainThread(listener: (Long, Long) -> Unit): UploadProgressConfig {
            val main = Executor { command ->
                if (!handler.post(command)) throw RejectedExecutionException("Main looper stopped")
            }
            return UploadProgressConfig(main, 100L) { _, event ->
                listener(event.uploadedBytes, event.totalBytes)
            }
        }
    }
}

/** One queue per call. A slow observer holds at most one pending intermediate value. */
internal class UploadProgressDispatcher(
    private val call: Call,
    private val config: UploadProgressConfig,
    private val clock: () -> Long = System::nanoTime
) {
    private val intervalNanos = TimeUnit.MILLISECONDS.toNanos(config.intervalMillis)
    private val milestones = ArrayDeque<UploadProgress>()
    private var attempt = 0
    private var total = -1L
    private var first = true
    private var lastReport = 0L
    private var latest = -1L
    private var pending = false
    private var stopped = false
    private var aborted = false

    @Synchronized
    fun begin(length: Long): Int {
        attempt++
        aborted = false
        total = length
        latest = -1L
        first = true
        if (!stopped && attempt > 1) {
            milestones.add(UploadProgress(attempt, 0L, length, false))
            schedule()
        }
        return attempt
    }

    @Synchronized
    fun record(round: Int, bytes: Long, complete: Boolean) {
        if (stopped || aborted || round != attempt) return
        if (first || complete) {
            first = false
            latest = -1L
            lastReport = clock()
            milestones.add(UploadProgress(round, bytes, total, complete))
        } else {
            latest = bytes
            if (clock() - lastReport < intervalNanos) return
        }
        schedule()
    }

    // The extra hop keeps even a direct executor or a rejecting executor off Cronet threads.
    private fun schedule() {
        if (pending) return
        pending = true
        dispatchers.execute {
            try {
                config.executor.execute { drain() }
            } catch (_: RuntimeException) {
                cancel()
            }
        }
    }

    private fun drain() {
        while (true) {
            val event = synchronized(this) {
                if (stopped || call.isCanceled) {
                    cancel()
                    return
                }
                val next = milestones.pollFirst()
                if (next != null) {
                    next
                } else if (latest >= 0L && clock() - lastReport >= intervalNanos) {
                    val progress = UploadProgress(attempt, latest, total, false)
                    latest = -1L
                    lastReport = clock()
                    progress
                } else {
                    pending = false
                    return
                }
            }
            try {
                config.listener.onProgress(call, event)
            } catch (_: Exception) {
                cancel()
                return
            }
        }
    }

    @Synchronized
    fun abort(round: Int) {
        if (round != attempt) return
        aborted = true
        latest = -1L
        while (milestones.peekLast()?.attempt == round) milestones.removeLast()
    }

    @Synchronized
    fun cancel() {
        stopped = true
        pending = false
        milestones.clear()
        latest = -1L
    }

    private companion object {
        val dispatchers = Executors.newCachedThreadPool()
    }
}
