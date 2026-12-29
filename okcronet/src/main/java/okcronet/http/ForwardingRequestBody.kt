package okcronet.http

import okio.BufferedSink
import java.io.IOException

/**
 * Forwards to the public [delegate] (`delegate()` in Java). Override [length] when
 * [writeTo] changes the byte count, returning -1 if the new length is unknown.
 *
 * Uploads treat this wrapper as a custom stream so overrides run even for regular
 * file descriptors. The upload owns descriptors in [delegate], including nested parts.
 * Do not close or reuse them after handing the body to a call.
 */
open class ForwardingRequestBody(
    @get:JvmName("delegate")
    val delegate: RequestBody
) : RequestBody() {
    override fun contentType(): MediaType? = delegate.contentType()

    @Throws(IOException::class)
    override fun length(): Long = delegate.length()

    @Throws(IOException::class)
    override fun writeTo(sink: BufferedSink) {
        delegate.writeTo(sink)
    }

    override fun isOneShot(): Boolean = delegate.isOneShot()

    override fun toString(): String = "${javaClass.simpleName}($delegate)"
}
