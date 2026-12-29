package okcronet.http

import okcronet.http.MediaType.Companion.toMediaType
import okcronet.http.MediaType.Companion.toMediaTypeOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class MediaTypeTest {
    @Test
    fun tokensEscapedPairsAndEmptySegmentsPreserveParameterSemantics() {
        val token = "!#$%&'*+-.^_`|~09AZaz"
        val type = "$token/$token;\t$token=$token; ;a=\"\"; A=second;b=\"a\\\"b\\\\c\\; d\";".toMediaType()
        assertEquals(token.lowercase(), type.type)
        assertEquals(token.lowercase(), type.subtype)
        assertEquals(token, type.parameter(token))
        assertEquals("", type.parameter("A"))
        assertEquals("a\"b\\c; d", type.parameter("b"))
        val single = "multipart/mixed; charset='utf-8'; BoUnDaRy='abc'".toMediaType()
        assertEquals("utf-8", single.parameter("charset"))
        assertEquals("'abc'", single.parameter("boundary"))
    }

    @Test
    fun rejectsInvalidTokensWhitespaceAndQuotedStrings() {
        val invalid = mutableListOf(
            "te{xt/plain", "text/pl}ain", "text/plain; a{=1", "text/plain; a=b}",
            "text/plain; a=", "text/plain; a=\"tail\\", "text/plain; a=\"tail\\\"",
            "text/plain; a=\"unclosed", "text/plain; a=\"x\"y", "text/plain; a=é"
        )
        for (space in listOf("\r", "\n", "\r\n", "\u000c", "\u000b")) {
            invalid += "text/plain;$space needs=space"
        }
        for (char in ('\u0000'..'\u001f') + listOf('\u007f', '中')) {
            invalid += "text/plain; a=\"x${char}y\""
            invalid += "text/plain; a=\"x\\${char}y\""
        }
        for (input in invalid) {
            assertNull(input, input.toMediaTypeOrNull())
            assertThrows(input, IllegalArgumentException::class.java) { input.toMediaType() }
        }
    }
}
