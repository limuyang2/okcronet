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
package okcronet.download

import okcronet.CronetTimeoutException
import okcronet.DownloadControl
import okcronet.RealCall
import okcronet.TimeoutPhase
import okcronet.transfer.TransferProgressDispatcher
import okio.Buffer
import okio.Source
import okio.Timeout
import org.chromium.net.UrlRequest
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Single Okio consumer. Cronet owns inFlight until it returns the buffer or a terminal event. */
internal class CronetResponseSource(
    private val request: UrlRequest,
    readTimeoutMillis: Long,
    private val length: Long,
    synthetic: Boolean = false,
    private val progress: TransferProgressDispatcher? = null,
    private val call: RealCall? = null,
    private val onEnd: () -> Unit = {}
) : Source, DownloadControl {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val timeout = Timeout().timeout(readTimeoutMillis, TimeUnit.MILLISECONDS)
    private val ended = AtomicBoolean()
    private val round = progress?.begin(length) ?: 0
    private var front: ByteBuffer? = null
    private var ready: ByteBuffer? = null
    private var inFlight: ByteBuffer? = null
    private var reading = false
    private var closed = false
    private var canceled: IOException? = null
    private var networkDone = synthetic
    private var failure: IOException? = null
    private var eof = false
    private var pausedAt = 0L
    private var pausedNanos = 0L

    @Volatile
    override var isPaused = false
        private set

    @Volatile
    override var receivedBytes = 0L
        private set

    @Volatile
    override var deliveredBytes = 0L
        private set

    override fun timeout() = timeout

    override fun pause(): Boolean = lock.withLock {
        if (closed || canceled != null || eof || isPaused || failure != null) return false
        pausedAt = System.nanoTime()
        isPaused = true
        changed.signalAll()
        true
    }

    override fun resume(): Boolean = lock.withLock {
        if (!isPaused) return false
        resumeLocked()
        true
    }

    private fun resumeLocked() {
        if (isPaused) {
            pausedNanos += System.nanoTime() - pausedAt
            isPaused = false
        }
        changed.signalAll()
    }

    fun completed(buffer: ByteBuffer) {
        lock.withLock {
            if (inFlight !== buffer) return
            inFlight = null
            if (closed || canceled != null || networkDone) return
            buffer.flip()
            receivedBytes += buffer.remaining()
            ready = buffer
            changed.signalAll()
        }
    }

    fun networkFinished(error: IOException? = null) {
        lock.withLock {
            inFlight = null
            if (networkDone) return
            networkDone = true
            failure = error
            // A remote failure must wake a paused reader. Deliver the valid prefix first.
            if (error != null) resumeLocked() else changed.signalAll()
        }
    }

    fun networkCanceled() = stop(IOException("Request canceled"), fromNetwork = true)

    override fun read(sink: Buffer, byteCount: Long): Long {
        require(byteCount >= 0L) { "byteCount < 0: $byteCount" }
        lock.withLock {
            check(!closed) { "Response source closed" }
            check(!reading) { "Concurrent response reads" }
            canceled?.let { throw it }
            if (byteCount == 0L) return 0L
            if (eof) return -1L
            reading = true
        }
        try {
            val count = readNext(sink, byteCount)
            progress?.record(round, deliveredBytes, count == -1L)
            if (count == -1L) finish(true)
            return count
        } catch (e: IOException) {
            // The reader can observe the deadline before the watchdog. Claim the cause
            // before cancel() releases the last body and finishes the call.
            val error = call?.cancellationException() ?: e
            cancel(error)
            throw error
        } finally {
            lock.withLock { reading = false }
        }
    }

    private fun readNext(sink: Buffer, byteCount: Long): Long {
        val budget = timeout.timeoutNanos()
        var waitStart = 0L
        while (true) {
            val submit = lock.withLock {
                canceled?.let { throw it }
                if (closed) throw IOException("Response source closed")
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException("interrupted")
                if (timeout.hasDeadline() && timeout.deadlineNanoTime() - System.nanoTime() <= 0L) {
                    throw CronetTimeoutException(phase = TimeoutPhase.READ)
                }
                val current = front
                if (!isPaused && current != null && current.hasRemaining()) {
                    return drain(current, sink, byteCount)
                }

                if (!isPaused && ready != null) {
                    front = ready
                    ready = null
                    // Recycle the drained block as the next target. Only the first prefetch
                    // needs a second allocation. Small responses keep a single buffer.
                    if (!networkDone && deliveredBytes >= BLOCK_SIZE &&
                        (length < 0 || receivedBytes < length)
                    ) {
                        reserve(current)
                    } else {
                        null
                    }
                } else if (!isPaused && networkDone) {
                    front = null
                    failure?.let { throw it }
                    if (length >= 0L && deliveredBytes != length) {
                        throw IOException("Expected $length response bytes but received $deliveredBytes")
                    }
                    eof = true
                    return -1L
                } else if (!isPaused && inFlight == null) {
                    front = null
                    reserve(current)
                } else {
                    val now = System.nanoTime()
                    val activeNow = (if (isPaused) pausedAt else now) - pausedNanos
                    if (waitStart == 0L) waitStart = activeNow
                    val remaining = if (budget == 0L || isPaused) {
                        Long.MAX_VALUE
                    } else {
                        budget - (activeNow - waitStart)
                    }
                    awaitData(now, remaining)
                    null
                }
            }
            // No Cronet calls under the state lock. A direct executor may call back inline.
            if (submit != null) {
                try {
                    request.read(submit)
                } catch (e: RuntimeException) {
                    networkFinished(IOException("Cronet read failed", e))
                }
            }
        }
    }

    private fun drain(buffer: ByteBuffer, sink: Buffer, byteCount: Long): Long {
        val count = minOf(byteCount, buffer.remaining().toLong()).toInt()
        val limit = buffer.limit()
        buffer.limit(buffer.position() + count)
        try {
            sink.write(buffer)
        } finally {
            buffer.limit(limit)
        }
        deliveredBytes += count
        return count.toLong()
    }

    private fun reserve(recycled: ByteBuffer?): ByteBuffer {
        val capacity = if (length in 0L..BLOCK_SIZE.toLong()) maxOf(1, length.toInt()) else BLOCK_SIZE
        val target = recycled ?: ByteBuffer.allocateDirect(capacity)
        target.clear()
        inFlight = target
        return target
    }

    private fun awaitData(now: Long, idleNanos: Long) {
        if (idleNanos <= 0L) throw CronetTimeoutException(phase = TimeoutPhase.READ)
        val deadline = if (timeout.hasDeadline()) timeout.deadlineNanoTime() - now else Long.MAX_VALUE
        try {
            changed.awaitNanos(minOf(idleNanos, deadline))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Interrupted reading the response").apply { initCause(e) }
        }
    }

    fun cancel(reason: IOException = IOException("Request canceled")) = stop(reason)

    override fun close() = stop(null)

    private fun stop(reason: IOException?, fromNetwork: Boolean = false) {
        val cancelNetwork = lock.withLock {
            if (fromNetwork) {
                inFlight = null
                if (networkDone) return
                networkDone = true
            }
            if (closed || canceled != null || eof) return
            if (reason == null) closed = true else canceled = reason
            front = null
            ready = null
            resumeLocked()
            !networkDone
        }
        finish(false)
        if (cancelNetwork) request.cancel()
    }

    private fun finish(success: Boolean) {
        if (ended.compareAndSet(false, true)) {
            if (!success) progress?.cancel()
            onEnd()
        }
    }

    private companion object {
        const val BLOCK_SIZE = 64 * 1024
    }
}
