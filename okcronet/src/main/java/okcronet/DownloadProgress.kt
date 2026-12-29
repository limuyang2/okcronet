/*
 * MIT License
 *
 * Copyright (c) 2023 LiMuYang
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package okcronet

import okcronet.transfer.TransferProgressDispatcher
import java.util.concurrent.Executor

/** Decoded response bytes delivered to Okio. Buffering and peek can advance this count. */
class DownloadProgress internal constructor(
    val downloadedBytes: Long,
    /** -1 when the decoded size is unknown. */
    val totalBytes: Long,
    /** True only once the consumer observes EOF. */
    val bodyComplete: Boolean
)

fun interface DownloadProgressListener {
    fun onProgress(call: Call, progress: DownloadProgress)
}

internal class DownloadProgressConfig(
    private val executor: Executor,
    private val intervalMillis: Long,
    private val listener: DownloadProgressListener
) {
    init {
        require(intervalMillis >= 0L) { "Negative download progress interval" }
    }

    fun dispatcher(call: Call) = TransferProgressDispatcher(call, executor, intervalMillis) {
        listener.onProgress(call, DownloadProgress(it.bytes, it.total, it.complete))
    }
}
