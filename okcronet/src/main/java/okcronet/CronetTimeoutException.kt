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

import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

enum class TimeoutPhase {
    CALL, RESPONSE_HEADERS, READ, WRITE, FIRST_EVENT, UNKNOWN, SSE_SESSION
}

class CronetTimeoutException(
    message: String = "Time out",
    val phase: TimeoutPhase
) : InterruptedIOException(message) {
    // Retain the original Kotlin default-argument bridge as well as both Java constructors.
    @JvmOverloads
    constructor(message: String = "Time out") : this(message, TimeoutPhase.UNKNOWN)
}

internal fun remainingNanos(timeoutMillis: Long, deadlineNanos: Long?, since: Long = System.nanoTime()): Long {
    val now = System.nanoTime()
    val idle = if (timeoutMillis == 0L) {
        Long.MAX_VALUE
    } else {
        TimeUnit.MILLISECONDS.toNanos(timeoutMillis) - (now - since)
    }
    return minOf(idle, deadlineNanos?.minus(now) ?: Long.MAX_VALUE)
}
