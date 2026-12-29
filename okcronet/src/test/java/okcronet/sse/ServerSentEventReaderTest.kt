package okcronet.sse

import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.ProtocolException

class ServerSentEventReaderTest {
    private fun ServerSentEventReader.nextEvent(): ServerSentEvent? {
        while (true) {
            val frame = nextFrame() ?: return null
            if (frame is ServerSentEventReader.Frame.Message) return frame.event
        }
    }

    private fun reader(input: String, limit: Int = 1024): ServerSentEventReader {
        val bytes = Buffer().writeUtf8(input)
        val source = object : ForwardingSource(bytes) {
            override fun read(sink: Buffer, byteCount: Long) = super.read(sink, 1)
        }
        return ServerSentEventReader(source.buffer(), limit)
    }

    @Test
    fun bytewiseBomMultilineAndMixedLineEndings() {
        val events = reader(
            "\uFEFFid: 42\r\n: heartbeat\rignored\nretry: 500\r\n\r\n" +
                "event: delta\rdata:  你好🌍\r\ndata: a:b\n\n" +
                "event: ignored\n\nid: bad\u0000id\ndata\r\r" +
                "id\ndata:reset\n\n" +
                "data: incomplete\n"
        )
        assertEquals(ServerSentEvent("42", "delta", " 你好🌍\na:b", 500), events.nextEvent())
        assertEquals(ServerSentEvent("42", null, "", 500), events.nextEvent())
        assertEquals(ServerSentEvent(null, null, "reset", 500), events.nextEvent())
        assertNull(events.nextEvent())
    }

    @Test
    fun invalidRetryAndEmptyBlocksDoNotReplaceServerHint() {
        val events = reader(
            "retry: 0\n\nretry: +1\nretry: -12\nretry: 9s\nretry: １２\n" +
                "retry: 99999999999999999999999\n\nevent: reset\n\n" +
                "data:\ndata:\n\ndata: \uFEFFend\r\rdata: lost"
        )
        assertEquals(ServerSentEvent(null, null, "\n", 0), events.nextEvent())
        assertEquals(ServerSentEvent(null, null, "\uFEFFend", 0), events.nextEvent())
        assertNull(events.nextEvent())
    }

    @Test
    fun limitsIncludeUtf8BytesAndJoinedNewlines() {
        assertEquals("你\n你", reader("data:你\ndata:你\n\n", 8).nextEvent()?.data)
        assertThrows(ProtocolException::class.java) { reader("data:你好", 10).nextEvent() }
        assertThrows(ProtocolException::class.java) {
            reader("data:你\ndata:你\ndata:你\n\n", 10).nextEvent()
        }
        assertThrows(ProtocolException::class.java) { reader(":heartbeat", 5).nextEvent() }
    }
}
