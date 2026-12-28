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

import okcronet.http.FileRequestBody
import okcronet.http.MultipartBody
import okcronet.http.RequestBody
import okcronet.upload.MemoryUploadReader
import okcronet.upload.UploadReaderFactory
import okcronet.upload.PipeUploadReader
import okcronet.upload.UploadReader
import okio.Buffer
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Reads framing, memory and file parts on Cronet's upload executor, including after rewind. */
internal class MultipartUploadReader(
    body: MultipartBody,
    override val contentLength: Long,
    private val writeTimeoutMillis: Long
) : UploadReader {
    private val parts = mutableListOf<UploadReader>()
    private var index = 0
    private val fileCount = body.pathFileCount()
    private var fileIndex = 0

    private fun MultipartBody.pathFileCount(): Int = parts.sumOf {
        when (val part = it.body) {
            is FileRequestBody -> 1
            is MultipartBody -> part.pathFileCount()
            else -> 0
        }
    }
    private val replay = ReplayStore()
    @Volatile
    private var closed = false

    init {
        val framing = Buffer()
        append(body, framing)
        drainFraming(framing)
    }

    private fun append(multipart: MultipartBody, framing: Buffer) {
        multipart.writeParts(framing) { body, length ->
            if (body is MultipartBody) {
                append(body, framing)
            } else {
                drainFraming(framing)
                if (body is FileRequestBody) fileIndex++
                val releaseAtEof = fileCount > MAX_OPEN_FILES && fileIndex >= MAX_OPEN_FILES
                parts += UploadReaderFactory.directReader(body, length, releaseAtEof)
                    ?: RecordedPart(body, length)
            }
        }
    }

    private fun drainFraming(framing: Buffer) {
        if (!framing.exhausted()) parts += MemoryUploadReader(ByteBuffer.wrap(framing.readByteArray()))
    }

    override fun read(target: ByteBuffer): Int {
        if (closed) throw IOException("Upload closed")
        val start = target.position()
        while (target.hasRemaining() && index < parts.size) {
            val part = parts[index]
            // Deliver ready bytes before waiting on arbitrary user code.
            if (part is RecordedPart && target.position() != start) break
            val count = part.read(target)
            if (count == -1) {
                index++
            } else if (part is RecordedPart) {
                break
            }
        }
        return if (target.position() == start) -1 else target.position() - start
    }

    override fun rewind() {
        if (closed) throw IOException("Upload closed")
        for (i in 0..minOf(index, parts.lastIndex)) parts[i].rewind()
        index = 0
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        var failure: IOException? = null
        for (resource in parts + replay) {
            try {
                resource.close()
            } catch (e: IOException) {
                if (failure == null) failure = e else failure.addSuppressed(e)
            }
        }
        failure?.let { throw it }
    }

    private companion object {
        const val MAX_OPEN_FILES = 8
    }

    /**
     * A custom part may be one-shot. Replay its consumed prefix, then continue the same
     * producer after a partial rewind. Ordinary files and byte arrays never enter this path.
     */
    private inner class RecordedPart(body: RequestBody, private val length: Long) : UploadReader {
        override val contentLength = length
        private val input = PipeUploadReader(body, length, writeTimeoutMillis)
        private var offset = -1L
        private var recorded = 0L
        private var position = 0L
        private var complete = false

        override fun read(target: ByteBuffer): Int {
            if (position < recorded) {
                val count = replay.read(offset + position, recorded - position, target)
                position += count
                return count
            }
            if (complete) return -1

            val start = target.position()
            val count = input.read(target)
            if (count == -1) {
                if (length >= 0 && recorded != length) throw IOException("Short multipart part")
                complete = true
                input.close()
                return -1
            }
            if (length >= 0 && recorded + count > length) throw IOException("Long multipart part")
            if (offset == -1L) offset = replay.size
            val data = target.duplicate()
            data.position(start)
            data.limit(start + count)
            replay.append(data)
            recorded += count
            position += count
            return count
        }

        override fun rewind() {
            position = 0L
        }

        override fun close() = input.close()
    }

    // Only opaque parts are recorded, in wire order. Share one memory budget and at most
    // one file across all parts. Positional reads leave the append position untouched.
    private class ReplayStore : Closeable {
        private var memory: ByteBuffer? = null
        private var file: FileChannel? = null
        private var closed = false

        var size = 0L
            private set

        @Synchronized
        fun append(data: ByteBuffer) {
            if (closed) throw IOException("Upload closed")
            val count = data.remaining()
            if (size + count <= MEMORY_LIMIT) {
                val buffer = memory ?: ByteBuffer.allocate(MEMORY_LIMIT).also { memory = it }
                buffer.put(data)
            } else {
                val channel = file ?: spillToFile()
                channel.writeFully(data)
            }
            size += count
        }

        @Synchronized
        fun read(offset: Long, remaining: Long, target: ByteBuffer): Int {
            if (closed) throw IOException("Upload closed")
            val count = minOf(remaining, target.remaining().toLong()).toInt()
            val channel = file
            if (channel == null) {
                target.put(checkNotNull(memory).array(), offset.toInt(), count)
                return count
            }
            val slice = target.slice()
            slice.limit(count)
            val read = channel.read(slice, offset)
            if (read <= 0) throw IOException("Incomplete multipart replay data")
            target.position(target.position() + read)
            return read
        }

        private fun spillToFile(): FileChannel {
            val path = File.createTempFile("okcronet-upload-", ".tmp")
            // Unlink the file before writing any request data. Closing the descriptor
            // releases its storage on success, cancellation or process exit.
            val channel = try {
                RandomAccessFile(path, "rw").channel
            } catch (e: IOException) {
                path.delete()
                throw e
            }
            file = channel
            if (!path.delete()) throw IOException("Cannot unlink multipart replay file")
            memory?.let {
                it.flip()
                channel.writeFully(it)
                memory = null
            }
            return channel
        }

        private fun FileChannel.writeFully(source: ByteBuffer) {
            while (source.hasRemaining()) {
                if (write(source) <= 0) throw IOException("Cannot store multipart replay data")
            }
        }

        @Synchronized
        override fun close() {
            closed = true
            memory = null
            file?.close()
        }

        private companion object {
            const val MEMORY_LIMIT = 64 * 1024
        }
    }
}
