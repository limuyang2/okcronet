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

import okcronet.http.ByteArrayRequestBody
import okcronet.http.ByteStringRequestBody
import okcronet.http.FileDescriptorRequestBody
import okcronet.http.FileRequestBody
import okcronet.http.FormBody
import okcronet.http.ForwardingRequestBody
import okcronet.http.MultipartBody
import okcronet.http.RequestBody
import java.io.IOException
import java.nio.ByteBuffer

internal object UploadReaderFactory {
    private const val SMALL_BODY_LIMIT = 1024L * 1024

    fun create(
        body: RequestBody,
        writeTimeoutMillis: Long,
    ): ReaderUploadDataProvider {
        val reader = open(body, writeTimeoutMillis, null)
        return ReaderUploadDataProvider(reader, reader is MemoryUploadReader)
    }

    fun open(body: RequestBody, writeTimeoutMillis: Long, expectedLength: Long?): UploadReader {
        try {
            val length = body.length()
            if (length < -1L || expectedLength != null && expectedLength != length) {
                throw IOException("Invalid upload length $length, expected $expectedLength")
            }
            return directReader(body, length) ?: when {
                body is MultipartBody -> MultipartUploadReader(body, length, writeTimeoutMillis)
                length == 0L -> emptyReader(body)
                else -> {
                    val pipe = PipeUploadReader(body, length, writeTimeoutMillis)
                    if (length in 1..SMALL_BODY_LIMIT && !body.isOneShot()) BufferedUploadReader(pipe) else pipe
                }
            }
        } catch (failure: Throwable) {
            // Readers open files and start writers lazily. During construction only the
            // caller's transferred descriptors (including unvisited parts) need closing.
            closeDescriptors(body, failure)
            throw failure
        }
    }

    fun emptyReader(body: RequestBody) = MemoryUploadReader(ByteBuffer.allocate(0)) {
        closeDescriptors(body)
    }

    fun closeDescriptors(body: RequestBody, failure: Throwable? = null) {
        when (body) {
            is FileDescriptorRequestBody -> try {
                body.closeDescriptor()
            } catch (e: IOException) {
                if (failure !== e) failure?.addSuppressed(e)
            }
            is ForwardingRequestBody -> closeDescriptors(body.delegate, failure)
            is MultipartBody -> body.parts.forEach { closeDescriptors(it.body, failure) }
        }
    }

    fun directReader(body: RequestBody, length: Long, releaseFileAtEof: Boolean = false): UploadReader? =
        when (body) {
            is ByteArrayRequestBody -> MemoryUploadReader(
                ByteBuffer.wrap(body.bytes, body.offset, body.byteCount).slice()
            )
            is ByteStringRequestBody -> MemoryUploadReader(body.bytes.asByteBuffer())
            is FormBody -> MemoryUploadReader(body.encodedBytes.asByteBuffer())
            is FileRequestBody -> FileUploadReader(length, file = body.file, releaseAtEof = releaseFileAtEof)
            is FileDescriptorRequestBody if length >= 0L ->
                FileUploadReader(length, descriptor = body.descriptor)
            else -> null
        }
}
