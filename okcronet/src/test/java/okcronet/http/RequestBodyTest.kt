package okcronet.http

import okcronet.http.MediaType.Companion.toMediaType
import okcronet.http.MultipartBody.Part
import okcronet.upload.UploadReaderFactory
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class RequestBodyTest {
    @Test
    fun formDecodesSpacesPlusAndPercentEscapesWithoutChangingWireBytes() {
        val form = FormBody.Builder().add("中 +", "文 %")
            .addEncoded("a+b%2Bc", "%E4%B8%AD+%25%zz%2%").build()
        assertEquals("中 +", form.name(0))
        assertEquals("文 %", form.value(0))
        assertEquals("a b+c", form.name(1))
        assertEquals("中 %%zz%2%", form.value(1))
        assertEquals("a+b%2Bc", form.encodedName(1))
        assertEquals("%E4%B8%AD+%25%zz%2%", form.encodedValue(1))
        assertEquals("%E4%B8%AD%20%2B=%E6%96%87%20%25&a+b%2Bc=%E4%B8%AD+%25%zz%2%", replay(form))
    }

    @Test
    fun customCharsetOnlyAffectsFormEncoding() {
        val form = FormBody.Builder(Charsets.ISO_8859_1).add("é", "à").build()
        assertEquals("%E9", form.encodedName(0))
        assertEquals("%E0", form.encodedValue(0))
        assertEquals("\ufffd", form.name(0))
        assertEquals("\ufffd", form.value(0))
        assertEquals("%E9=%E0", replay(form))
    }

    @Test
    fun boundaryAndTypeAreValidatedByBothConstructionPaths() {
        val part = Part.create(RequestBody.EMPTY)
        val allowed = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789'+_.-"
        for (boundary in listOf("a", allowed, "x".repeat(70), "'abc'")) {
            val body = MultipartBody.Builder(boundary).addPart(part).build()
            assertEquals(boundary, body.boundary)
            assertEquals(boundary, body.contentType().parameter("boundary"))
            assertTrue(replay(body).endsWith("--$boundary--\r\n"))
        }
        for (boundary in listOf("", "x".repeat(71), "a b", "a;b", "\"", "\r\n", "a\n", "\t", "é", ":", "?", "/", "\u0000")) {
            assertThrows(IllegalArgumentException::class.java) { MultipartBody.Builder(boundary) }
            assertThrows(IllegalArgumentException::class.java) {
                MultipartBody(boundary.encodeUtf8(), MultipartBody.MIXED, listOf(part))
            }
        }
        for (text in listOf("text/plain", "multipart/mixed; boundary=x", "multipart/form-data; Boundary=\"\"")) {
            val type = text.toMediaType()
            assertThrows(IllegalArgumentException::class.java) { MultipartBody.Builder().setType(type) }
            assertThrows(IllegalArgumentException::class.java) {
                MultipartBody("abc".encodeUtf8(), type, listOf(part))
            }
        }
    }

    @Test
    fun nestedPartsExposeTheSameObjectsAndReplayWithMatchingLengths() {
        val inner = MultipartBody.Builder("inner").addFormDataPart("name", "中文").build()
        val form = FormBody.Builder().add("a", "b").build()
        val outer = MultipartBody.Builder("outer").setType(MultipartBody.FORM)
            .addPart(Part.create(inner)).addPart(Part.create(form)).build()
        assertEquals(2, outer.size)
        assertSame(outer.parts[0], outer.part(0))
        assertSame(inner, outer.part(0).body)
        assertSame(form, outer.part(1).body)
        val wire = replay(outer)
        assertTrue(wire.startsWith("--outer\r\nContent-Type: multipart/mixed; boundary=inner\r\n"))
        assertTrue(wire.contains("Content-Length: ${inner.length()}\r\n\r\n${replay(inner)}"))
        assertTrue(wire.endsWith("a=b\r\n--outer--\r\n"))
    }

    private fun replay(body: RequestBody): String {
        val wire = Buffer().also(body::writeTo).readByteArray()
        assertEquals(wire.size.toLong(), body.length())
        UploadReaderFactory.open(body, 1000, body.length()).use { reader ->
            repeat(2) {
                val buffer = ByteBuffer.allocate(wire.size)
                while (buffer.hasRemaining()) assertTrue(reader.read(buffer) > 0)
                assertEquals(-1, reader.read(ByteBuffer.allocate(1)))
                assertArrayEquals(wire, buffer.array())
                reader.rewind()
            }
        }
        return wire.toString(Charsets.UTF_8)
    }
}
