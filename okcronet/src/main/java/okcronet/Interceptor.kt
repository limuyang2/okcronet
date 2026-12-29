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

import okcronet.http.Request
import okcronet.http.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * @author 李沐阳
 * @date 2024/1/23
 * @description
 */
fun interface Interceptor {
    @Throws(IOException::class)
    fun intercept(chain: Chain): Response

    /**
     * Timeout overrides apply to the returned chain and leave the call deadline in force.
     * Use zero to disable a limit or a positive duration that converts to at least one millisecond.
     */
    interface Chain {
        fun request(): Request

        @Throws(IOException::class)
        fun proceed(request: Request): Response

        fun call(): Call

        /** Current cookie, response header and idle body read timeout, or zero for no limit. */
        fun readTimeoutMillis(): Long = throw UnsupportedOperationException("readTimeoutMillis")

        /** Current upload idle timeout, or zero for no limit. */
        fun writeTimeoutMillis(): Long = throw UnsupportedOperationException("writeTimeoutMillis")

        /** Returns a chain with a new read timeout for downstream calls to [proceed]. */
        fun withReadTimeout(timeout: Long, unit: TimeUnit): Chain =
            throw UnsupportedOperationException("withReadTimeout")

        /** Returns a chain with a new write timeout for downstream calls to [proceed]. */
        fun withWriteTimeout(timeout: Long, unit: TimeUnit): Chain =
            throw UnsupportedOperationException("withWriteTimeout")
    }
}
