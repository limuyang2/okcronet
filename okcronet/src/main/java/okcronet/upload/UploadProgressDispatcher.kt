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
package okcronet.upload

import okcronet.Call
import okcronet.UploadProgress
import okcronet.UploadProgressListener
import okcronet.transfer.MainThreadExecutor
import okcronet.transfer.TransferProgressDispatcher
import java.util.concurrent.Executor

internal class UploadProgressConfig(
    val executor: Executor,
    val intervalMillis: Long,
    val listener: UploadProgressListener
) {
    init {
        require(intervalMillis >= 0L) { "Negative upload progress interval" }
    }

    companion object {
        fun mainThread(listener: (Long, Long) -> Unit) =
            UploadProgressConfig(MainThreadExecutor, 100L) { _, event ->
                listener(event.uploadedBytes, event.totalBytes)
            }
    }
}

internal class UploadProgressDispatcher(
    call: Call,
    config: UploadProgressConfig,
    clock: () -> Long = System::nanoTime
) : TransferProgressDispatcher(call, config.executor, config.intervalMillis, clock, { event ->
    config.listener.onProgress(call, UploadProgress(event.attempt, event.bytes, event.total, event.complete))
})
