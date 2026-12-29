package io.github.limuyang2.okcronet

import okcronet.http.MediaType.Companion.toMediaType
import okcronet.http.FormBody
import okcronet.http.MultipartBody
import okcronet.http.Request
import okcronet.http.RequestBody
import okcronet.http.RequestBody.Companion.toRequestBody
import okcronet.http.toUploadDataProvider
import okio.Buffer
import okio.BufferedSink
import okio.ByteString.Companion.toByteString
import org.chromium.net.UploadDataProvider
import org.chromium.net.UploadDataSink
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class UploadDataProviderTest {
    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun memoryBodies_preserveSliceAndEncodingOnRewind() {
        val bytes = byteArrayOf(0, 1, 2, 3, 4)
        assertReplay(bytes.toRequestBody(offset = 1, byteCount = 3), byteArrayOf(1, 2, 3))
        assertReplay(bytes.toByteString().toRequestBody(), bytes)
        val text = "上传"
        assertReplay(
            text.toRequestBody("text/plain; charset=utf-16le".toMediaType()),
            text.toByteArray(Charsets.UTF_16LE)
        )
    }

    @Test
    fun boundarySizes_preserveOffsetLimitAndSentinels() {
        for (size in listOf(0, 1, 8191, 8192, 8193, 65535, 65536, 65537, 1048575, 1048576, 1048577)) {
            val bytes = ByteArray(size) { (it * 7).toByte() }
            val body = object : RequestBody() {
                override fun contentType() = null
                override fun length() = size.toLong()
                override fun writeTo(sink: BufferedSink) {
                    sink.write(bytes)
                }
            }
            for (input in listOf(body, bytes.toRequestBody(), bytes.toByteString().toRequestBody())) {
                input.toUploadDataProvider().use { provider ->
                    assertEquals(size.toLong(), provider.length)
                    val target = ByteBuffer.allocateDirect(16387)
                    val out = Buffer()
                    while (out.size < size) {
                        target.clear()
                        target.put(0, 43)
                        target.put(target.capacity() - 1, 45)
                        target.position(1)
                        target.limit(target.capacity() - 1)
                        val result = TestSink()
                        provider.read(result, target)
                        assertNull(result.error)
                        assertEquals(1, result.successfulReads)
                        assertTrue(target.position() > 1)
                        assertEquals(target.capacity() - 1, target.limit())
                        target.flip()
                        assertEquals(43, target.get().toInt())
                        out.write(target)
                        target.clear()
                        assertEquals(45, target.get(target.capacity() - 1).toInt())
                    }
                    assertArrayEquals(bytes, out.readByteArray())
                }
            }
        }
    }

    @Test
    fun fileReplacedAfterLength_bindsOriginalChannelBeforeFirstRead() {
        val file = files.newFile().apply { writeText("A") }
        val replacement = files.newFile().apply { writeText("B") }
        file.toRequestBody().toUploadDataProvider().use {
            assertEquals(1L, it.length)
            Files.move(replacement.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
            assertArrayEquals("A".toByteArray(), it.readAll())
            it.rewind(TestSink())
            assertArrayEquals("A".toByteArray(), it.readAll())
        }
    }

    @Test
    fun smallCustomBody_replayUsesEncodedBytesOnce() {
        val bytes = ByteArray(1024 * 1024) { it.toByte() }
        var writes = 0
        val body = object : RequestBody() {
            override fun length() = bytes.size.toLong()
            override fun contentType() = null
            override fun writeTo(sink: BufferedSink) {
                writes++
                sink.write(bytes)
            }
        }
        assertReplay(body, bytes)
        assertEquals(1, writes)
    }

    @Test
    fun formBuilderReuse_preservesEncodedBytesAndLength() {
        val builder = FormBody.Builder().add("first", "a+b")
        val original = builder.build()
        builder.add("second", "value")
        assertReplay(original, "first=a%2Bb".toByteArray())
    }

    @Test
    fun fileTruncatedAfterLength_failsWithNoSuccessfulReads() {
        val file = files.newFile().apply { writeBytes(ByteArray(64)) }
        file.toRequestBody().toUploadDataProvider().use { provider ->
            assertEquals(64L, provider.length)
            file.writeBytes(byteArrayOf())
            val sink = TestSink()
            provider.read(sink, ByteBuffer.allocateDirect(32))
            assertTrue(sink.error is IOException)
            assertEquals(0, sink.successfulReads)
        }
    }

    @Test
    fun largeFileAndByteArray_supportRewind() {
        val bytes = ByteArray(2 * 1024 * 1024 + 1) { it.toByte() }
        val file = files.newFile().apply { writeBytes(bytes) }
        assertReplay(file.toRequestBody(), bytes)
        assertReplay(bytes.toRequestBody(), bytes)
    }

    @Test
    fun largeMultipart_rewindsBeforeDuringAndAfterFileReads() {
        val file = files.newFile().apply { writeBytes(ByteArray(1024 * 1024) { it.toByte() }) }
        val nested = MultipartBody.Builder("inner")
            .addFormDataPart("file", file.name, file.toRequestBody())
            .build()
        val builder = MultipartBody.Builder("outer")
            .addFormDataPart("key", "测试")
            .addFormDataPart("nested", null, nested)
            .addFormDataPart("tail", null, byteArrayOf(9, 8, 7).toRequestBody(offset = 1, byteCount = 2))
        val body = builder.build()
        builder.addFormDataPart("later", "ignored")
        assertEquals(3, body.parts.size)
        val encoded = Buffer().apply { body.writeTo(this) }.readByteArray()
        body.toUploadDataProvider().use {
            assertEquals(encoded.size.toLong(), it.length)
            it.rewind(TestSink())
            val partial = ByteBuffer.allocateDirect(65536)
            it.read(TestSink(), partial)
            assertEquals(partial.capacity(), partial.position())
            it.rewind(TestSink())
            assertArrayEquals(encoded, it.readAll())
            it.rewind(TestSink())
            assertArrayEquals(encoded, it.readAll())
        }
    }

    @Test
    fun multipart_partialReplayContinuesOneShotPartsAndReplaysWholeBody() {
        val bytes = ByteArray(1100000) { (it * 31).toByte() }
        var writes = 0
        fun part(length: Long) = object : RequestBody() {
            override fun contentType() = null
            override fun length() = length
            override fun writeTo(sink: BufferedSink) {
                writes++
                sink.write(bytes)
            }
        }
        fun multipart() = MultipartBody.Builder("stable")
            .addFormDataPart("a", "first", part(bytes.size.toLong()))
            .addFormDataPart("b", "second", part(-1L))
            .build()
        val expected = Buffer().apply { multipart().writeTo(this) }.readByteArray()
        writes = 0
        multipart().toUploadDataProvider().use { provider ->
            val prefix = Buffer()
            val target = ByteBuffer.allocateDirect(32768)
            while (prefix.size < 1200000) {
                target.clear()
                val sink = TestSink()
                provider.read(sink, target)
                assertNull(sink.error)
                assertTrue(target.position() > 0)
                target.flip()
                prefix.write(target)
            }
            assertArrayEquals(expected.copyOf(prefix.size.toInt()), prefix.readByteArray())
            provider.rewind(TestSink())
            assertArrayEquals(expected, provider.readAll())
            provider.rewind(TestSink())
            assertArrayEquals(expected, provider.readAll())
            assertEquals(2, writes)
        }
    }

    @Test
    fun fixedLengthMultipart_replaysDistinctPartsAcrossMemoryLimitTwice() {
        val first = ByteArray(64 * 1024) { (it * 7).toByte() }
        val second = ByteArray(1024 * 1024) { (it * 31 + 1).toByte() }
        fun oneShot(bytes: ByteArray) = object : RequestBody() {
            private var written = false

            override fun contentType() = null
            override fun length() = bytes.size.toLong()
            override fun writeTo(sink: BufferedSink) {
                check(!written) { "A one-shot part was written twice" }
                written = true
                sink.write(bytes)
            }
        }

        val body = MultipartBody.Builder("replay")
            .addPart(MultipartBody.Part.create(oneShot(first)))
            .addPart(MultipartBody.Part.create(oneShot(second)))
            .build()
        // Build the expected wire bytes independently of MultipartBody's encoder.
        val expected = Buffer()
            .writeUtf8("--replay\r\nContent-Length: ${first.size}\r\n\r\n")
            .write(first)
            .writeUtf8("\r\n--replay\r\nContent-Length: ${second.size}\r\n\r\n")
            .write(second)
            .writeUtf8("\r\n--replay--\r\n")
            .readByteArray()

        body.toUploadDataProvider().use { provider ->
            assertEquals(expected.size.toLong(), provider.length)
            assertArrayEquals(expected, provider.readAll())
            repeat(2) {
                val sink = TestSink()
                provider.rewind(sink)
                assertEquals(1, sink.rewinds)
                assertArrayEquals(expected, provider.readAll())
            }
        }
    }

    @Test
    fun multipart_atomicReplacement_replaysOriginalFile() {
        val original = ByteArray(1024 * 1024) { 1 }
        val file = files.newFile().apply { writeBytes(original) }
        val replacement = files.newFile().apply { writeBytes(ByteArray(original.size) { 2 }) }
        val body = MultipartBody.Builder().addFormDataPart("file", file.name, file.toRequestBody()).build()
        body.toUploadDataProvider().use { provider ->
            val first = provider.readAll()
            Files.move(replacement.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
            provider.rewind(TestSink())
            assertArrayEquals(first, provider.readAll())
        }
    }

    @Test
    fun smallBody_timeoutBeforeFirstByte_stopsWriter() {
        val stopped = CountDownLatch(1)
        val body = object : RequestBody() {
            override fun length() = 1L
            override fun contentType() = null
            override fun writeTo(sink: BufferedSink) {
                try {
                    CountDownLatch(1).await(2, TimeUnit.SECONDS)
                    sink.writeByte(42)
                } finally {
                    stopped.countDown()
                }
            }
        }
        body.toUploadDataProvider(200).use {
            val sink = TestSink()
            it.read(sink, ByteBuffer.allocateDirect(32))
            assertTrue(sink.error?.cause is TimeoutException)
            assertEquals(0, sink.successfulReads)
            assertTrue(stopped.await(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun multipart_fileSizeChangedBeforeReplay_reportsReadError() {
        val file = files.newFile().apply { writeBytes(ByteArray(1024 * 1024)) }
        val body = MultipartBody.Builder()
            .addFormDataPart("file", file.name, file.toRequestBody())
            .build()
        body.toUploadDataProvider().use { provider ->
            provider.readAll()
            file.writeBytes(byteArrayOf(1))
            provider.rewind(TestSink())
            val sink = TestSink()
            provider.read(sink, ByteBuffer.allocateDirect(32768))
            assertTrue(sink.error is IOException)
            assertEquals(0, sink.successfulReads)
        }
    }

    @Test
    fun streamingWriter_fillsMultipleOkioSegmentsPerRead() {
        val bytes = ByteArray(2 * 1024 * 1024) { it.toByte() }
        val body = object : RequestBody() {
            override fun contentType() = null
            override fun length() = bytes.size.toLong()
            override fun writeTo(sink: BufferedSink) {
                sink.write(bytes)
            }
        }
        body.toUploadDataProvider().use { provider ->
            val target = ByteBuffer.allocateDirect(32768)
            provider.read(TestSink(), target)
            assertEquals(32768, target.position())
            val actual = ByteArray(target.position())
            target.flip()
            target.get(actual)
            assertArrayEquals(bytes.copyOf(32768), actual)
        }
    }

    @Test
    fun streamingWriter_propagatesFailuresAndChecksLengthBeforeSuccess() {
        val size = 1024 * 1024 + 1
        for (actual in listOf(size - 1, size, size + 1)) {
            val body = object : RequestBody() {
                override fun contentType() = null
                override fun length() = size.toLong()
                override fun writeTo(sink: BufferedSink) {
                    sink.write(ByteArray(actual))
                    sink.close()
                    if (actual == size) throw IOException("writer failed after flush")
                }
            }
            body.toUploadDataProvider().use { provider ->
                val target = ByteBuffer.allocateDirect(32768)
                val sink = TestSink()
                var received = 0
                while (sink.error == null && received < size) {
                    target.clear()
                    provider.read(sink, target)
                    assertTrue(target.position() > 0 || sink.error != null)
                    received += target.position()
                }
                assertNotNull(sink.error)
            }
        }
    }

    @Test
    fun closingDuringRead_wakesReaderAndWriterWithTimeoutDisabled() {
        val writing = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val body = object : RequestBody() {
            override fun contentType() = null
            override fun length() = -1L
            override fun writeTo(sink: BufferedSink) {
                try {
                    writing.countDown()
                    CountDownLatch(1).await()
                } finally {
                    stopped.countDown()
                }
            }
        }
        val provider = body.toUploadDataProvider(writeTimeoutMillis = 0)
        val result = FutureTask {
            val sink = TestSink()
            provider.read(sink, ByteBuffer.allocateDirect(32))
            sink.error
        }
        provider.use {
            Thread(result).start()
            assertTrue(writing.await(2, TimeUnit.SECONDS))
        }
        assertNotNull(result.get(2, TimeUnit.SECONDS))
        assertTrue(stopped.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun smallMultipart_replaysAlreadyEncodedBytes() {
        var writes = 0
        val part = object : RequestBody() {
            override fun length() = 3L
            override fun contentType() = null
            override fun writeTo(sink: BufferedSink) {
                writes++
                sink.writeUtf8("abc")
            }
        }
        val body = MultipartBody.Builder().addFormDataPart("key", "file", part).build()
        body.toUploadDataProvider().use { provider ->
            val encoded = provider.readAll()
            assertEquals(body.length(), encoded.size.toLong())
            provider.rewind(TestSink())
            assertArrayEquals(encoded, provider.readAll())
            assertEquals(1, writes)
        }
    }

    @Test
    fun unknownLengthMultipart_preservesContentTypeAndStreamsToFinalChunk() {
        val part = object : RequestBody() {
            override fun length() = -1L
            override fun contentType() = null
            override fun writeTo(sink: BufferedSink) {
                sink.writeUtf8("stream")
            }
        }
        val body = MultipartBody.Builder().addFormDataPart("file", "file.txt", part).build()
        val request = Request.Builder().url("https://example.com")
            .header("Content-Length", "123")
            .post(body)
            .build()
        assertNull(request.header("Content-Length"))
        assertEquals(body.contentType().toString(), request.header("Content-Type"))
        val encoded = Buffer().apply { body.writeTo(this) }.readByteArray()
        body.toUploadDataProvider().use {
            assertEquals(-1L, it.length)
            assertArrayEquals(encoded, it.readAll())
        }
    }

    @Test
    fun closingPartialStream_unblocksWriterWhenPipeIsFull() {
        val outcome = CompletableFuture<Throwable?>()
        val body = object : RequestBody() {
            override fun length() = -1L
            override fun contentType() = null
            override fun writeTo(sink: BufferedSink) {
                // Exceed both the pipe and the reader's prefetch buffer.
                val result = runCatching { sink.write(ByteArray(256 * 1024)) }
                outcome.complete(result.exceptionOrNull())
                result.getOrThrow()
            }
        }
        val provider = body.toUploadDataProvider()
        provider.use {
            val sink = TestSink()
            it.read(sink, ByteBuffer.allocateDirect(32))
            assertNull(sink.error)
            assertEquals(1, sink.successfulReads)
            assertFalse("Writer should still be blocked", outcome.isDone)
        }
        provider.close()
        assertTrue(outcome.get(2, TimeUnit.SECONDS) is IOException)
    }

    @Test
    fun writeTimeout_stopsWaitingForData() {
        val blocked = CountDownLatch(1)
        val body = object : RequestBody() {
            override fun length() = -1L
            override fun contentType() = null
            override fun writeTo(sink: BufferedSink) {
                blocked.await()
            }
        }
        body.toUploadDataProvider(writeTimeoutMillis = 50).use { provider ->
            val sink = TestSink()
            provider.read(sink, ByteBuffer.allocateDirect(16))
            assertTrue(sink.error?.cause is TimeoutException)
        }
    }

    private fun assertReplay(body: RequestBody, expected: ByteArray) {
        body.toUploadDataProvider().use { provider ->
            assertEquals(expected.size.toLong(), provider.length)
            assertArrayEquals(expected, provider.readAll())
            provider.rewind(TestSink())
            assertArrayEquals(expected, provider.readAll())
        }
    }

    private fun UploadDataProvider.readAll(): ByteArray {
        val target = ByteBuffer.allocateDirect(32768)
        val output = Buffer()
        val expectedLength = length
        while (expectedLength == -1L || output.size < expectedLength) {
            target.clear()
            target.position(3)
            val sink = TestSink()
            read(sink, target)
            assertNull(sink.error)
            assertEquals(1, sink.successfulReads)
            assertEquals(target.capacity(), target.limit())
            assertTrue(target.position() > 3 || sink.finalChunk)
            target.flip()
            target.position(3)
            output.write(target)
            if (sink.finalChunk) {
                assertEquals(-1L, expectedLength)
                break
            }
        }
        return output.readByteArray()
    }

    private class TestSink : UploadDataSink() {
        var finalChunk = false
        var error: Exception? = null
        var successfulReads = 0
        var rewinds = 0

        override fun onReadSucceeded(finalChunk: Boolean) {
            successfulReads++
            this.finalChunk = finalChunk
        }

        override fun onReadError(exception: Exception) {
            error = exception
        }

        override fun onRewindError(exception: Exception) = throw AssertionError(exception)
        override fun onRewindSucceeded() {
            rewinds++
        }
    }
}
