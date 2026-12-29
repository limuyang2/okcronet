package okcronet.upload

import okcronet.http.ForwardingRequestBody
import okcronet.http.MultipartBody
import okcronet.http.RequestBody
import okcronet.http.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.BufferedSink
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

class UploadReaderFactoryTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun customStreamsRewindBeforeReadingAndOnlyReplayWhenBufferedOrEmpty() {
        val limit = 1024L * 1024
        for (length in listOf(0L, 1L, limit, limit + 1, -1L)) {
            val bytes = ByteArray(if (length < 0) 3 else length.toInt()) { it.toByte() }
            for (oneShot in listOf(false, true)) {
                val writes = AtomicInteger()
                val body = object : RequestBody() {
                    override fun contentType() = null
                    override fun length() = length
                    override fun isOneShot() = oneShot
                    override fun writeTo(sink: BufferedSink) {
                        writes.incrementAndGet()
                        sink.write(bytes)
                    }
                }
                UploadReaderFactory.open(body, 2000, length).use { reader ->
                    val buffered = length in 1..limit && !oneShot
                    assertEquals(buffered, reader is BufferedUploadReader)
                    assertEquals(length == 0L, reader is MemoryUploadReader)
                    reader.rewind()
                    assertEquals(0, writes.get())
                    assertArrayEquals(bytes, reader.readAll())
                    if (buffered || length == 0L) {
                        reader.rewind()
                        assertArrayEquals(bytes, reader.readAll())
                    } else {
                        assertTrue(reader is PipeUploadReader)
                        assertThrows(IOException::class.java) { reader.rewind() }
                    }
                    assertEquals(if (length == 0L) 0 else 1, writes.get())
                }
            }
        }
    }

    @Test
    fun oneShotPartResumesAfterPartialReplayInMemoryAndAfterSpill() {
        fun multipart(part: RequestBody) = MultipartBody.Builder("boundary")
            .addPart(MultipartBody.Part.create(part)).addFormDataPart("end", "tail").build()
        for (size in listOf(65536, 65537, 140000)) {
            val data = ByteArray(size) { (it * 31).toByte() }.toRequestBody()
            val expected = Buffer().also(multipart(data)::writeTo).readByteArray()
            val writes = AtomicInteger()
            val body = multipart(object : ForwardingRequestBody(data) {
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) {
                    check(writes.incrementAndGet() == 1)
                    super.writeTo(sink)
                }
            })
            assertTrue(body.isOneShot())
            UploadReaderFactory.open(body, 2000, body.length()).use { reader ->
                for (count in listOf(size / 2, size / 4)) {
                    val prefix = ByteBuffer.allocate(count)
                    while (prefix.hasRemaining()) assertTrue(reader.read(prefix) > 0)
                    assertArrayEquals(expected.copyOf(count), prefix.array())
                    reader.rewind()
                }
                assertArrayEquals(expected, reader.readAll())
                reader.rewind()
                reader.rewind()
                assertArrayEquals(expected, reader.readAll())
            }
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun wrappersTransformBytesFilesAndMultipartOnceAndReplayTheResult() {
        val file = directory.newFile().apply { writeText("file") }
        val multipart = MultipartBody.Builder().addFormDataPart("x", "y").build()
        for (data in listOf(byteArrayOf(42).toRequestBody(), file.toRequestBody(), multipart)) {
            val writes = AtomicInteger()
            val body = object : ForwardingRequestBody(data) {
                override fun length() = super.length() + 2
                override fun writeTo(sink: BufferedSink) {
                    writes.incrementAndGet()
                    sink.writeUtf8("[")
                    super.writeTo(sink)
                    sink.writeUtf8("]")
                }
            }
            val expected = Buffer().writeUtf8("[").also(data::writeTo).writeUtf8("]").readByteArray()
            UploadReaderFactory.open(body, 2000, expected.size.toLong()).use { reader ->
                assertArrayEquals(expected, reader.readAll())
                reader.rewind()
                assertArrayEquals(expected, reader.readAll())
            }
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun wrapperLengthMismatchAndFailuresBeforeOrAfterDelegateReachReader() {
        val data = "abc".toRequestBody()
        for (length in listOf(2L, 4L)) {
            val body = object : ForwardingRequestBody(data) {
                override fun length() = length
            }
            UploadReaderFactory.open(body, 2000, length).use { reader ->
                assertThrows(IOException::class.java) { reader.readAll() }
            }
        }
        for (after in listOf(false, true)) {
            val failure = IOException("wrapper")
            val body = object : ForwardingRequestBody(data) {
                override fun writeTo(sink: BufferedSink) {
                    if (after) {
                        super.writeTo(sink)
                        sink.close()
                    }
                    throw failure
                }
            }
            UploadReaderFactory.open(body, 2000, data.length()).use { reader ->
                assertSame(failure, assertThrows(IOException::class.java) { reader.readAll() }.cause)
            }
        }
    }

    private fun UploadReader.readAll(): ByteArray {
        val result = Buffer()
        val target = ByteBuffer.allocate(8192)
        while (read(target) != -1) {
            target.flip()
            result.write(target)
            target.clear()
        }
        return result.readByteArray()
    }
}
