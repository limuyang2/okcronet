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

import okcronet.http.CookieJar
import okcronet.http.MediaType.Companion.toMediaTypeOrNull
import okcronet.http.Request
import okcronet.http.Response
import okcronet.http.ResponseBody.Companion.asResponseBody
import java.io.IOException

class ResponseCallback(
    private val request: Request,
    readTimeoutMillis: Long,
    cookieJar: CookieJar? = null,
    isFollowRedirect: Boolean
) : SourceCallback(readTimeoutMillis, cookieJar, isFollowRedirect) {
    init {
        requestMethod = request.method
    }

    private val sharedResponse by lazy {
        val info = urlResponseInfo
        val contentType = info.headerValues("Content-Type").lastOrNull()?.toMediaTypeOrNull()
        val body = bufferedSource.asResponseBody(contentType, responseLength)
        body.control = downloadControl
        Response.Builder()
            .urlResponseInfo(info)
            .requestParameter(request)
            .body(body)
            .build()
    }

    /** The same buffered body is shared by all accesses to this response. */
    val response: Response
        @Throws(IOException::class)
        get() = sharedResponse
}
