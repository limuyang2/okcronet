package okcronet.sse

import okcronet.coroutines.StreamLineReader
import okio.BufferedSource
import okio.utf8Size
import java.net.ProtocolException

/** Parses one event at a time, retaining only the last ID and retry delay between events. */
internal class ServerSentEventReader(
    source: BufferedSource,
    private val maxEventBytes: Int,
    private var lastId: String? = null
) {
    private val lines = StreamLineReader(source, maxEventBytes)
    private var firstLine = true
    private var retryMillis: Long? = null

    fun nextEvent(): ServerSentEvent? {
        var type: String? = null
        var data: StringBuilder? = null
        var dataBytes = 0L
        while (true) {
            var line = lines.nextLine() ?: return null
            if (firstLine) {
                firstLine = false
                line = line.removePrefix("\uFEFF")
            }
            if (line.isEmpty()) {
                if (data != null) return ServerSentEvent(lastId, type, data.toString(), retryMillis)
                type = null
                continue
            }
            if (line[0] == ':') continue

            val field = line.substringBefore(':')
            val value = line.substringAfter(':', "").removePrefix(" ")
            when (field) {
                "data" -> {
                    dataBytes += value.utf8Size() + if (data == null) 0 else 1
                    if (dataBytes > maxEventBytes) {
                        throw ProtocolException("SSE data exceeds $maxEventBytes bytes")
                    }
                    if (data == null) data = StringBuilder() else data.append('\n')
                    data.append(value)
                }
                "event" -> type = value.ifEmpty { null }
                "id" -> if ('\u0000' !in value) lastId = value.ifEmpty { null }
                "retry" -> if (value.isNotEmpty() && value.all { it in '0'..'9' }) {
                    value.toLongOrNull()?.let { retryMillis = it }
                }
            }
        }
    }
}
