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

import okcronet.http.ByteArrayRequestBody
import okcronet.http.ByteStringRequestBody
import okcronet.http.FileDescriptorRequestBody
import okcronet.http.FileRequestBody
import okcronet.http.RequestBody
import okcronet.http.MultipartBody
import okcronet.upload.PipeUploadReader
import okcronet.upload.ReaderUploadDataProvider
import okio.Buffer
import org.chromium.net.UploadDataProvider
import org.chromium.net.UploadDataSink
import org.chromium.net.apihelpers.UploadDataProviders
import java.io.IOException
import java.nio.ByteBuffer

/**
 * 提供 Cronet 的 [UploadDataProvider]，用于将 RequestBody 进行上传。
 *
 * Provide Cronet's [UploadDataProvider] for uploading RequestBody.
 */
class UploadDataHelper private constructor() {

    companion object {

        private const val IN_MEMORY_BODY_LENGTH_THRESHOLD_BYTES = 1024L * 1024

        /**
         * 生成并获取 [UploadDataProvider]
         *
         * Generate and get [UploadDataProvider].
         *
         * @param requestBody 请求对象
         * @param writeTimeoutMillis 写入超时时间
         * @return
         */
        fun getUploadDataProvider(
            requestBody: RequestBody, writeTimeoutMillis: Long
        ): UploadDataProvider {
            when (requestBody) {
                is ByteArrayRequestBody -> return UploadDataProviders.create(
                    requestBody.bytes, requestBody.offset, requestBody.byteCount
                )
                is ByteStringRequestBody -> return UploadDataProviders.create(requestBody.bytes.asByteBuffer())
                is FileRequestBody -> return UploadDataProviders.create(requestBody.file)
            }

            val contentLength = requestBody.length()
            return when {
                // Cronet's descriptor provider only accepts regular files. Pipes have size -1.
                requestBody is FileDescriptorRequestBody && contentLength >= 0 ->
                    UploadDataProviders.create(requestBody.descriptor)
                contentLength == -1L || contentLength > IN_MEMORY_BODY_LENGTH_THRESHOLD_BYTES ->
                    ReaderUploadDataProvider(
                        if (requestBody is MultipartBody) {
                            MultipartUploadReader(requestBody, contentLength, writeTimeoutMillis)
                        } else {
                            PipeUploadReader(requestBody, contentLength, writeTimeoutMillis)
                        }
                    )
                else -> InMemoryRequestBodyConverter(requestBody, contentLength)
            }
        }

        /**
         * 在内存中实现的，将 okio 数据流的 [RequestBody] 转换为 Cronet 的 [UploadDataProvider]。
         *
         * 此策略不应用于大型请求 (以及长度不上限的请求)，以避免OOM问题。
         */
        private class InMemoryRequestBodyConverter(
            private val requestBody: RequestBody,
            private val contentLength: Long
        ) : UploadDataProvider() {

            private var provider: UploadDataProvider? = null

            override fun getLength(): Long = contentLength

            @Throws(IOException::class)
            override fun read(uploadDataSink: UploadDataSink, byteBuffer: ByteBuffer) {
                var delegate = provider
                if (delegate == null) {
                    val buffer = Buffer()
                    requestBody.writeTo(buffer)
                    if (buffer.size != contentLength) {
                        uploadDataSink.onReadError(
                            IOException("Expected $contentLength bytes but got ${buffer.size}")
                        )
                        return
                    }
                    delegate = UploadDataProviders.create(buffer.readByteArray())
                    provider = delegate
                }
                delegate.read(uploadDataSink, byteBuffer)
            }

            override fun rewind(uploadDataSink: UploadDataSink) {
                provider?.rewind(uploadDataSink) ?: uploadDataSink.onRewindSucceeded()
            }

            override fun close() {
                provider?.close()
            }
        }
    }
}

