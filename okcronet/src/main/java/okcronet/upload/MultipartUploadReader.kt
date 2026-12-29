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

import okcronet.http.FileRequestBody
import okcronet.http.MultipartBody
import okio.Buffer
import java.io.IOException
import java.nio.ByteBuffer

/** Reads framing, memory and file parts on Cronet's upload executor, including after rewind. */
internal class MultipartUploadReader(
    body: MultipartBody,
    override val contentLength: Long,
    private val writeTimeoutMillis: Long
) : UploadReader {
    private val parts = mutableListOf<UploadReader>()
    private var index = 0
    // Above the limit, keep the first seven open and share the eighth slot.
    private val fileCount = body.pathFileCount()
    private var fileIndex = 0
    private val replay = ReplayStore()

    @Volatile
    private var closed = false

    private fun MultipartBody.pathFileCount(): Int = parts.sumOf {
        when (val part = it.body) {
            is FileRequestBody -> 1
            is MultipartBody -> part.pathFileCount()
            else -> 0
        }
    }

    init {
        val framing = Buffer()
        append(body, framing)
        drainFraming(framing)

        var total = 0L
        for (part in parts) {
            if (part.contentLength == -1L) {
                total = -1L
                break
            }
            if (part.contentLength > Long.MAX_VALUE - total) throw IOException("Multipart too large")
            total += part.contentLength
        }
        if (total != contentLength) throw IOException("Multipart length changed")
    }

    private fun append(multipart: MultipartBody, framing: Buffer) {
        multipart.writeParts(framing) { body, length ->
            if (body is MultipartBody) {
                append(body, framing)
            } else {
                if (length < -1L) throw IOException("Invalid multipart length: $length")
                drainFraming(framing)
                if (body is FileRequestBody) fileIndex++
                val releaseAtEof = fileCount > MAX_OPEN_FILES && fileIndex >= MAX_OPEN_FILES
                parts += UploadReaderFactory.directReader(body, length, releaseAtEof) ?: when (length) {
                    0L -> UploadReaderFactory.emptyReader(body)
                    else -> ReplayUploadReader(PipeUploadReader(body, length, writeTimeoutMillis), replay)
                }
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
            if (part is ReplayUploadReader && target.position() != start) break
            val count = part.read(target)
            if (count == -1) {
                index++
            } else if (part is ReplayUploadReader) {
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
}
