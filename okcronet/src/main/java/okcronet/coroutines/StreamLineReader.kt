package okcronet.coroutines

import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8
import java.net.ProtocolException

/** Bounded UTF-8 line reader. A CR ends the line immediately, even on an idle connection. */
internal class StreamLineReader(
    private val source: BufferedSource,
    private val maxBytes: Int
) {
    private var skipLf = false
    var consumedBytes = 0L
        private set

    fun nextLine(): String? {
        if (skipLf) {
            skipLf = false
            if (!source.request(1)) return null
            if (source.buffer[0] == LF) {
                source.skip(1)
                consumedBytes++
            }
        }

        var scanned = 0L
        while (true) {
            val buffer = source.buffer
            val end = buffer.indexOfElement(ENDINGS, scanned)
            val size = if (end < 0) buffer.size else end
            if (size > maxBytes) throw ProtocolException("Line exceeds $maxBytes bytes")
            if (end >= 0) {
                val line = source.readUtf8(end)
                skipLf = source.readByte() == CR
                consumedBytes += end + 1
                return line
            }
            scanned = size
            if (!source.request(scanned + 1)) {
                consumedBytes += scanned
                return if (scanned == 0L) null else source.readUtf8(scanned)
            }
        }
    }

    private companion object {
        val ENDINGS = "\r\n".encodeUtf8()
        const val CR: Byte = 13
        const val LF: Byte = 10
    }
}
