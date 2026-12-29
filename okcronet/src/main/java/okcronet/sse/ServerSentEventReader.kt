package okcronet.sse

import okcronet.coroutines.StreamLineReader
import okio.BufferedSource
import okio.utf8Size
import java.net.ProtocolException

/** Comments and retry instructions may interrupt a partially assembled message. */
internal class ServerSentEventReader(
    source: BufferedSource,
    private val maxEventBytes: Int,
    initialId: String? = null,
    initialRetryMillis: Long? = null
) {
    private val lines = StreamLineReader(source, maxEventBytes)
    private var firstLine = true
    private var retryMillis = initialRetryMillis
    private var type: String? = null
    private var data: StringBuilder? = null
    private var dataBytes = 0L
    private var pendingId = initialId
    var lastId = initialId
        private set
    val consumedBytes get() = lines.consumedBytes

    sealed interface Frame {
        class Message(val event: ServerSentEvent) : Frame
        class Comment(val comment: String) : Frame
        class Retry(val millis: Long) : Frame
    }

    fun nextFrame(): Frame? {
        while (true) {
            var line = lines.nextLine() ?: return null
            if (firstLine) {
                firstLine = false
                line = line.removePrefix("\uFEFF")
            }
            if (line.isEmpty()) {
                lastId = pendingId
                val message = data?.let { ServerSentEvent(lastId, type, it.toString(), retryMillis) }
                type = null
                data = null
                dataBytes = 0L
                if (message != null) return Frame.Message(message)
                continue
            }
            if (line[0] == ':') return Frame.Comment(line.substring(1).removePrefix(" "))

            val field = line.substringBefore(':')
            val value = line.substringAfter(':', "").removePrefix(" ")
            when (field) {
                "data" -> {
                    dataBytes += value.utf8Size() + if (data == null) 0 else 1
                    if (dataBytes > maxEventBytes) {
                        throw ProtocolException("SSE data exceeds $maxEventBytes bytes")
                    }
                    val buffer = data?.append('\n') ?: StringBuilder().also { data = it }
                    buffer.append(value)
                }
                "event" -> type = value.ifEmpty { null }
                "id" -> if ('\u0000' !in value) pendingId = value.ifEmpty { null }
                "retry" -> if (value.isNotEmpty() && value.all { it in '0'..'9' }) {
                    val millis = value.toLongOrNull() ?: continue
                    retryMillis = millis
                    return Frame.Retry(millis)
                }
            }
        }
    }
}
