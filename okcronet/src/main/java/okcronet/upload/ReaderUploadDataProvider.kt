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

import okcronet.DirectExecutor
import org.chromium.net.UploadDataProvider
import org.chromium.net.UploadDataSink
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal interface UploadReader : Closeable {
    val contentLength: Long

    /** Advance position by the returned count, preserve limit and return -1 only at EOF. */
    @Throws(IOException::class)
    fun read(target: ByteBuffer): Int

    @Throws(IOException::class)
    fun rewind()
}

/** Cronet serializes read and rewind. Cancellation can arrive from another thread. */
internal class ReaderUploadDataProvider(
    private val reader: UploadReader,
    direct: Boolean = false
) : UploadDataProvider() {
    val executor: Executor = if (direct) DirectExecutor.INSTANCE else uploadExecutor
    private val closed = AtomicBoolean()
    private val contentLength = reader.contentLength
    private var bytesRead = 0L
    private var finished = false
    private var progress: UploadProgressDispatcher? = null
    private var attempt = 0
    private var started = false
    private var lengthAccepted = false
    var onClosed: (() -> Unit)? = null
    var onBodySupplied: (() -> Unit)? = null

    fun observe(dispatcher: UploadProgressDispatcher) {
        progress = dispatcher
        attempt = dispatcher.begin(contentLength)
    }

    override fun getLength(): Long {
        checkOpen()
        if (reader is FileUploadReader) {
            try {
                reader.prepare()
            } catch (e: Exception) {
                closeAfterFailure(e)
                throw e
            }
        }
        if (contentLength == 0L) reportEmptyBody(accepted = true)
        return contentLength
    }

    fun onRequestStarted() {
        if (contentLength == 0L) reportEmptyBody(accepted = false)
    }

    // getLength() can run inside start(), or later on Cronet's upload executor.
    @Synchronized
    private fun reportEmptyBody(accepted: Boolean) {
        if (accepted) lengthAccepted = true else started = true
        if (started && lengthAccepted && !finished) {
            finished = true
            progress?.record(attempt, 0L, true)
            onBodySupplied?.invoke()
        }
    }

    override fun read(uploadDataSink: UploadDataSink, byteBuffer: ByteBuffer) {
        val finalChunk = try {
            checkOpen()
            if (finished || contentLength == 0L || !byteBuffer.hasRemaining()) {
                throw IOException("Unexpected upload read")
            }
            val start = byteBuffer.position()
            val limit = byteBuffer.limit()
            val count = reader.read(byteBuffer)
            checkOpen()
            if (byteBuffer.limit() != limit || byteBuffer.position() - start != maxOf(count, 0)) {
                throw IOException("Upload reader returned an inconsistent buffer")
            }
            if (count == -1) {
                if (contentLength >= 0L) throw IOException("Expected $contentLength bytes but got $bytesRead")
                finished = true
                true
            } else {
                if (count <= 0 || count > Long.MAX_VALUE - bytesRead) {
                    throw IOException("Invalid upload read size: $count")
                }
                bytesRead += count
                if (contentLength >= 0L && bytesRead > contentLength) {
                    throw IOException("Upload exceeded $contentLength bytes")
                }
                finished = bytesRead == contentLength
                false
            }
        } catch (e: Exception) {
            closeAfterFailure(e)
            uploadDataSink.onReadError(e)
            return
        }
        progress?.record(attempt, bytesRead, finished)
        if (finished) onBodySupplied?.invoke()
        uploadDataSink.onReadSucceeded(finalChunk)
    }

    override fun rewind(uploadDataSink: UploadDataSink) {
        try {
            checkOpen()
            reader.rewind()
            checkOpen()
            bytesRead = 0L
            finished = false
        } catch (e: Exception) {
            closeAfterFailure(e)
            uploadDataSink.onRewindError(e)
            return
        }
        progress?.let {
            attempt = it.begin(contentLength)
            if (contentLength == 0L) {
                finished = true
                it.record(attempt, 0L, true)
            }
        }
        uploadDataSink.onRewindSucceeded()
    }

    private fun checkOpen() {
        if (closed.get()) throw IOException("Upload closed")
    }

    fun closeAfterFailure(failure: Throwable) {
        progress?.abort(attempt)
        try {
            close()
        } catch (e: Exception) {
            if (failure !== e) failure.addSuppressed(e)
        }
    }

    fun cancel() {
        // Never queue cancellation behind the reads it must wake.
        progress?.abort(attempt)
        if (closed.compareAndSet(false, true)) {
            onClosed?.invoke()
            cleanupExecutor.execute {
                try {
                    reader.close()
                } catch (_: IOException) {
                    // Cancellation already owns the terminal result.
                }
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            onClosed?.invoke()
            reader.close()
        }
    }

    private companion object {
        val uploadExecutor = Executors.newFixedThreadPool(4)
        val cleanupExecutor = Executors.newCachedThreadPool()
    }
}
