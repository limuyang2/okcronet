package io.github.limuyang2.okcronet

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okcronet.http.MultipartBody
import okcronet.http.RequestBody.Companion.toRequestBody
import okcronet.http.toUploadDataProvider
import okio.Buffer
import org.chromium.net.UploadDataProvider
import org.chromium.net.UploadDataSink
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer

@RunWith(AndroidJUnit4::class)
class FileDescriptorUploadTest {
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
