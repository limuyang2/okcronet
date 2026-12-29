package io.github.limuyang2.okcronet

import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okcronet.Call
import okcronet.Callback
import okcronet.CronetClient
import okcronet.CronetTimeoutException
import okcronet.Dispatcher
import okcronet.http.MultipartBody
import okcronet.http.Request
import okcronet.http.RequestBody
import okcronet.http.RequestBody.Companion.toRequestBody
import okcronet.http.Response
import okcronet.http.toUploadDataProvider
import okio.Buffer
import org.chromium.net.CronetEngine
import org.chromium.net.UploadDataProvider
import org.chromium.net.UploadDataSink
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class FileDescriptorUploadTest {
    private enum class Stop { CANCEL, TIMEOUT, REJECT }

    @Test
    fun queuedCancellationTimeoutAndRejectionReleaseUnopenedDescriptors() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = CronetEngine.Builder(context).build()
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = Dispatcher(executor).apply { maxRequests = 1 }
        val gate = CountDownLatch(1)
        val request = Request.Builder().url("https://example.com/").build()
        val client = CronetClient.Builder(engine).setDispatcher(dispatcher)
            .addInterceptor { throw IOException("unexpected execution") }.build()
        fun enqueue(call: Call): CompletableFuture<IOException> {
            val result = CompletableFuture<IOException>()
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { result.complete(e) }
                override fun onResponse(call: Call, response: Response) = error("unexpected response")
            })
            return result
        }
        try {
            executor.execute { gate.await(10, TimeUnit.SECONDS) }
            val blocker = enqueue(client.newCall(request))
            for (stop in Stop.entries) {
                if (stop == Stop.REJECT) {
                    executor.shutdown()
                    gate.countDown()
                    blocker.get(2, TimeUnit.SECONDS)
                    assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
                }
                for (nested in listOf(false, true)) {
                    val (reader, writer) = ParcelFileDescriptor.createPipe()
                    writer.close()
                    reader.use {
                        val fd = reader.fileDescriptor
                        val part = reader.toRequestBody()
                        val body = if (nested) {
                            val inner = MultipartBody.Builder().addFormDataPart("data", null, part).build()
                            MultipartBody.Builder().addFormDataPart("nested", null, inner).build()
                        } else part
                        val call = client.newCall(request.newBuilder().post(body).build())
                        if (stop == Stop.TIMEOUT) call.timeout().timeout(150, TimeUnit.MILLISECONDS)
                        val failure = enqueue(call)
                        if (stop == Stop.CANCEL) call.cancel()
                        val error = failure.get(2, TimeUnit.SECONDS)
                        when (stop) {
                            Stop.REJECT -> assertTrue(error.cause is RejectedExecutionException)
                            Stop.TIMEOUT -> assertTrue(error is CronetTimeoutException)
                            Stop.CANCEL -> assertEquals("Request canceled", error.message)
                        }
                        assertFalse(fd.valid())
                    }
                }
            }
        } finally {
            gate.countDown()
            executor.shutdownNow()
            engine.shutdown()
        }
    }

    @Test
    fun closeBeforeRead_releasesEmptyFileAndUnvisitedParts() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("unread", ".bin", cache)
        try {
            for (multipart in listOf(false, true)) {
                val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                val fd = pfd.fileDescriptor
                val body = if (multipart) {
                    MultipartBody.Builder().addFormDataPart("key", "value")
                        .addFormDataPart("empty", "zero", pfd.toRequestBody()).build()
                } else {
                    pfd.toRequestBody()
                }
                val provider = body.toUploadDataProvider()
                provider.close()
                provider.close()
                assertFalse(fd.valid())
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun creationFailure_closesEvenUnvisitedDescriptors() {
        val (reader, writer) = ParcelFileDescriptor.createPipe()
        val fd = reader.fileDescriptor
        writer.close()
        val failure = object : RequestBody() {
            override fun contentType() = null
            override fun length(): Long = throw IOException("unknown source")
            override fun writeTo(sink: okio.BufferedSink) = error("unexpected write")
        }
        val body = MultipartBody.Builder()
            .addFormDataPart("first", null, failure)
            .addFormDataPart("second", null, reader.toRequestBody())
            .build()
        assertThrows(IOException::class.java) { body.toUploadDataProvider() }
        assertFalse(fd.valid())
    }

    @Test
    fun multipart_openFileBudget_isSharedAndReleasedOnClose() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val dir = File(cache, "budget-${System.nanoTime()}").apply { check(mkdir()) }
        val prefix = dir.canonicalPath + "/"
        fun openFileCount(): Int = checkNotNull(File("/proc/self/fd").listFiles()).count {
            runCatching { Os.readlink(it.path).startsWith(prefix) }.getOrDefault(false)
        }
        try {
            for (count in listOf(7, 8, 9, 48)) {
                val builder = MultipartBody.Builder()
                repeat(count) { index ->
                    val file = File(dir, "file-$index").apply { writeBytes(ByteArray(8192)) }
                    builder.addFormDataPart("file", file.name, file.toRequestBody())
                }
                val provider = builder.build().toUploadDataProvider()
                assertEquals(0, openFileCount())
                provider.use {
                    val target = ByteBuffer.allocateDirect(4096)
                    var read = 0L
                    var peak = 0
                    while (read < provider.length) {
                        target.clear()
                        provider.read(TestSink(), target)
                        assertTrue(target.position() > 0)
                        read += target.position()
                        peak = maxOf(peak, openFileCount())
                    }
                    assertEquals(minOf(count, 8), peak)
                }
                assertEquals(0, openFileCount())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun nestedFiles_rewindChecksIdentityAfterCrossingOpenFileBudget() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val dir = File(cache, "files-${System.nanoTime()}").apply { check(mkdir()) }
        try {
            val paths = List(12) { i -> File(dir, "p$i").apply { writeBytes(ByteArray(8192) { i.toByte() }) } }
            val nested = MultipartBody.Builder()
            paths.drop(6).forEach { nested.addFormDataPart("n", it.name, it.toRequestBody()) }
            val outer = MultipartBody.Builder()
            paths.take(6).forEach { outer.addFormDataPart("o", it.name, it.toRequestBody()) }
            val body = outer.addFormDataPart("nested", null, nested.build()).build()
            val expected = Buffer().apply { body.writeTo(this) }.readByteArray()
            body.toUploadDataProvider().use { provider ->
                fun readAll(): ByteArray {
                    val result = Buffer()
                    val buffer = ByteBuffer.allocateDirect(4096)
                    while (result.size < provider.length) {
                        buffer.clear()
                        provider.read(TestSink(), buffer)
                        assertTrue(buffer.position() > 0)
                        buffer.flip()
                        result.write(buffer)
                    }
                    return result.readByteArray()
                }
                assertArrayEquals(expected, readAll())
                provider.rewind(TestSink())
                assertArrayEquals(expected, readAll())
                val replacement = File(dir, "replacement").apply { writeBytes(ByteArray(8192)) }
                assertTrue(replacement.renameTo(paths.last()))
                provider.rewind(TestSink())
                val error = assertThrows(AssertionError::class.java) { readAll() }
                assertTrue(error.cause is IOException)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun multipart_rewindsRegularDescriptorAndOneShotPipe() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("multipart", ".bin", cache)
        try {
            val bytes = ByteArray(1024 * 1024 + 1) { it.toByte() }
            file.writeBytes(bytes)
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val (reader, writer) = ParcelFileDescriptor.createPipe()
            val fileFd = descriptor.fileDescriptor
            val pipeFd = reader.fileDescriptor
            ParcelFileDescriptor.AutoCloseOutputStream(writer).use { it.write(42) }
            val body = MultipartBody.Builder()
                .addFormDataPart("file", "file.bin", descriptor.toRequestBody())
                .addFormDataPart("pipe", "pipe.bin", reader.toRequestBody())
                .build()
            body.toUploadDataProvider().use { provider ->
                assertEquals(-1L, provider.length)
                val partial = ByteBuffer.allocateDirect(32768)
                provider.read(TestSink(), partial)
                provider.rewind(TestSink())
                val first = provider.readChunked()
                assertTrue(first.size > bytes.size)
                provider.rewind(TestSink())
                assertArrayEquals(first, provider.readChunked())
            }
            assertFalse(fileFd.valid())
            assertFalse(pipeFd.valid())
        } finally {
            file.delete()
        }
    }

    private fun UploadDataProvider.readChunked(): ByteArray {
        val output = Buffer()
        val buffer = ByteBuffer.allocateDirect(32768)
        val sink = TestSink()
        do {
            buffer.clear()
            read(sink, buffer)
            assertTrue(buffer.position() > 0 || sink.finalChunk)
            buffer.flip()
            output.write(buffer)
        } while (!sink.finalChunk)
        return output.readByteArray()
    }

    @Test
    fun regularFile_rewindsAndClosesDescriptor() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("upload", ".bin", cache)
        try {
            file.writeBytes(byteArrayOf(42))
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val fd = descriptor.fileDescriptor
            descriptor.toRequestBody().toUploadDataProvider().use { provider ->
                assertEquals(1L, provider.length)
                val sink = TestSink()
                val buffer = ByteBuffer.allocateDirect(1)
                provider.read(sink, buffer)
                assertEquals(42, buffer.get(0).toInt())
                provider.rewind(sink)
                buffer.clear()
                provider.read(sink, buffer)
                assertEquals(1, buffer.position())
                assertEquals(42, buffer.get(0).toInt())
            }
            assertFalse(fd.valid())
        } finally {
            file.delete()
        }
    }

    @Test
    fun pipe_usesChunkedUploadAndClosesDescriptor() {
        val (reader, writer) = ParcelFileDescriptor.createPipe()
        val fd = reader.fileDescriptor
        ParcelFileDescriptor.AutoCloseOutputStream(writer).use { it.write(42) }
        reader.toRequestBody().toUploadDataProvider().use { provider ->
            assertEquals(-1L, provider.length)
            val buffer = ByteBuffer.allocateDirect(8)
            val sink = TestSink()
            provider.read(sink, buffer)
            assertFalse(sink.finalChunk)
            assertEquals(42, buffer.get(0).toInt())
            buffer.clear()
            provider.read(sink, buffer)
            assertTrue(sink.finalChunk)
        }
        assertFalse(fd.valid())
    }

    private class TestSink : UploadDataSink() {
        var finalChunk = false

        override fun onReadSucceeded(finalChunk: Boolean) {
            this.finalChunk = finalChunk
        }

        override fun onReadError(exception: Exception) = throw AssertionError(exception)
        override fun onRewindError(exception: Exception) = throw AssertionError(exception)
        override fun onRewindSucceeded() = Unit
    }
}
