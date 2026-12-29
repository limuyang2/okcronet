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

import okcronet.CronetTimeoutException
import okcronet.TimeoutPhase
import okcronet.http.RequestBody
import okio.Buffer
import okio.ForwardingSink
import okio.Pipe
import okio.buffer
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** The writer owns the pipe sink. Only the Cronet reader ever touches its ByteBuffer. */
internal class PipeUploadReader(
    private val body: RequestBody,
    override val contentLength: Long,
    timeoutMillis: Long
) : UploadReader {
    private val pipe = Pipe(BUFFER_SIZE)
    private val pending = Buffer()
    private var writer: Future<*>? = null
    private var remaining = contentLength
    private var exhausted = false

    @Volatile
    private var closed = false
    @Volatile
    private var failure: Throwable? = null

    init {
        pipe.source.timeout().timeout(timeoutMillis, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    private fun startWriter() {
        if (closed) throw IOException("Upload closed")
        writer = writers.submit {
            try {
                // A wrapper may close its sink and still fail before writeTo() returns.
                // Publish EOF only after the entire write has succeeded.
                val sink = object : ForwardingSink(pipe.sink) {
                    override fun close() = Unit
                }.buffer()
                body.writeTo(sink)
                sink.close()
                pipe.sink.close()
            } catch (t: Throwable) {
                failure = t
                pipe.cancel()
            }
        }
    }

    override fun read(target: ByteBuffer): Int {
        if (closed) throw IOException("Upload closed")
        if (exhausted) return -1
        if (writer == null) startWriter()
        if (pending.exhausted() && !fill()) {
            if (remaining > 0L) throw IOException("Upload ended $remaining bytes early")
            exhausted = true
            return -1
        }

        // A single Buffer.read() consumes at most one Okio segment.
        val start = target.position()
        while (target.hasRemaining() && !pending.exhausted()) {
            pending.read(target)
        }
        val count = target.position() - start
        if (contentLength >= 0L) {
            remaining -= count
            if (remaining < 0L) throw IOException("Upload exceeded $contentLength bytes")
            // Cronet won't request another read after this block. Wait for writeTo()
            // to return successfully and check for excess data without a probe buffer.
            if (remaining == 0L) {
                if (!pending.exhausted() || fill()) throw IOException("Upload exceeded $contentLength bytes")
                exhausted = true
            }
        }
        return count
    }

    private fun fill(): Boolean {
        try {
            return pipe.source.read(pending, BUFFER_SIZE) != -1L
        } catch (e: InterruptedIOException) {
            if (Thread.currentThread().isInterrupted) throw e
            throw CronetTimeoutException("Upload timed out", TimeoutPhase.WRITE).apply {
                initCause(TimeoutException(e.message))
            }
        } catch (e: IOException) {
            val cause = failure ?: throw e
            throw IOException("Request body write failed", cause)
        }
    }

    override fun rewind() {
        if (closed) throw IOException("Upload closed")
        if (writer != null) throw IOException("Cannot replay an unbuffered request body")
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        pipe.cancel()
        writer?.cancel(true)
        UploadReaderFactory.closeDescriptors(body)
    }

    private companion object {
        const val BUFFER_SIZE = 64L * 1024

        // Writers may block on backpressure, independently of Cronet's upload executor.
        val writers: ExecutorService = Executors.newCachedThreadPool()
    }
}

/** Small, known-length user bodies stay replayable without running writeTo on an upload worker. */
internal class BufferedUploadReader(private val input: PipeUploadReader) : UploadReader {
    override val contentLength = input.contentLength
    private var cached: MemoryUploadReader? = null

    override fun read(target: ByteBuffer): Int {
        val ready = cached ?: materialize().also { cached = it }
        return ready.read(target)
    }

    private fun materialize(): MemoryUploadReader {
        val data = ByteBuffer.allocate(contentLength.toInt())
        input.use {
            while (data.hasRemaining()) {
                if (it.read(data) == -1) throw IOException("Incomplete upload body")
            }
        }
        data.flip()
        return MemoryUploadReader(data)
    }

    override fun rewind() {
        cached?.rewind()
    }

    override fun close() = input.close()
}
