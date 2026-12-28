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

import okcronet.http.FileDescriptorRequestBody
import okcronet.http.MultipartBody
import okcronet.http.RequestBody
import okio.Buffer
import okio.ForwardingSink
import okio.Pipe
import okio.buffer
import org.chromium.net.UploadDataProvider
import org.chromium.net.UploadDataSink
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class StreamingUploadDataProvider(
    body: RequestBody,
    private val contentLength: Long,
    writeTimeoutMillis: Long
) : UploadDataProvider() {
    private val reader = when (body) {
        is MultipartBody -> MultipartUploadReader(body, writeTimeoutMillis)
        else -> StreamingBodyReader(body, writeTimeoutMillis)
    }
    private var bytesRead = 0L

    override fun getLength() = contentLength

    override fun read(uploadDataSink: UploadDataSink, byteBuffer: ByteBuffer) {
        val finalChunk = try {
            require(byteBuffer.hasRemaining()) { "Empty upload buffer" }
            val count = reader.read(byteBuffer)
            if (contentLength == -1L) {
                count == -1
            } else {
                if (count == -1) throw IOException("Expected $contentLength bytes but got $bytesRead")
                bytesRead += count
                // Cronet never asks for another read after the advertised length.
                if (bytesRead > contentLength ||
                    (bytesRead == contentLength && reader.read(ByteBuffer.allocate(1)) != -1)
                ) {
                    throw IOException("Upload exceeded $contentLength bytes")
                }
                false
            }
        } catch (e: Exception) {
            closeAfterFailure(e)
            uploadDataSink.onReadError(e)
            return
        }
        uploadDataSink.onReadSucceeded(finalChunk)
    }

    override fun rewind(uploadDataSink: UploadDataSink) {
        try {
            reader.rewind()
            bytesRead = 0L
        } catch (e: Exception) {
            closeAfterFailure(e)
            uploadDataSink.onRewindError(e)
            return
        }
        uploadDataSink.onRewindSucceeded()
    }

    fun closeAfterFailure(failure: Throwable) {
        try {
            close()
        } catch (e: IOException) {
            failure.addSuppressed(e)
        }
    }

    override fun close() = reader.close()
}

internal interface UploadReader : Closeable {
    /** Returns the number of bytes put into target, or -1 at EOF. */
    fun read(target: ByteBuffer): Int

    fun rewind()
}

/** The writer owns the pipe sink. Only the Cronet reader ever touches its ByteBuffer. */
internal class StreamingBodyReader(
    private val body: RequestBody,
    timeoutMillis: Long
) : UploadReader {
    private val pipe = Pipe(BUFFER_SIZE)
    private val pending = Buffer()
    private var writer: Future<*>? = null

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
        if (writer == null) startWriter()
        if (pending.exhausted()) {
            try {
                if (pipe.source.read(pending, BUFFER_SIZE) == -1L) return -1
            } catch (e: InterruptedIOException) {
                if (Thread.currentThread().isInterrupted) throw e
                throw IOException("Upload timed out", TimeoutException(e.message))
            } catch (e: IOException) {
                val cause = failure ?: throw e
                throw IOException("Request body write failed", cause)
            }
        }

        // Buffer.read(ByteBuffer) drains at most one Okio segment. Use all ready segments
        // without waiting for another write if the producer is slow or explicitly flushed.
        val start = target.position()
        while (target.hasRemaining() && !pending.exhausted()) {
            pending.read(target)
        }
        return target.position() - start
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
        if (body is FileDescriptorRequestBody) body.descriptor.close()
    }

    private companion object {
        const val BUFFER_SIZE = 64L * 1024

        // Writers may block on backpressure, independently of Cronet's upload executor.
        val writers = Executors.newCachedThreadPool()
    }
}
