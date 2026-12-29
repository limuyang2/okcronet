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

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Keep the same open file across rewinds, except for the shared slot in a large multipart. */
internal class FileUploadReader(
    override val contentLength: Long,
    private val file: File? = null,
    private val descriptor: ParcelFileDescriptor? = null,
    private val releaseAtEof: Boolean = false
) : UploadReader {
    private var channel: FileChannel? = null
    private var identity: FileIdentity? = null
    private var remaining = contentLength
    private var closed = false

    @Synchronized
    private fun open(): FileChannel {
        if (closed) throw IOException("Upload closed")
        val input = if (file != null) {
            FileInputStream(file)
        } else {
            ParcelFileDescriptor.AutoCloseInputStream(checkNotNull(descriptor))
        }
        val source = input.channel
        channel = source
        if (source.size() != contentLength) throw IOException("Upload file size changed")
        if (releaseAtEof) {
            val current = try {
                val stat = Os.fstat(input.fd)
                FileIdentity(stat.st_dev, stat.st_ino, stat.st_size)
            } catch (e: ErrnoException) {
                throw IOException("Cannot identify upload file", e)
            }
            if (identity != null && identity != current) {
                throw IOException("Upload file changed before replay")
            }
            identity = current
        }
        if (descriptor != null) source.position(0L)
        return source
    }

    // Bind the path when Cronet first obtains the length, even for empty files.
    override fun prepare() {
        if (channel == null) open()
    }

    override fun read(target: ByteBuffer): Int {
        val source = channel ?: open()
        if (remaining == 0L) {
            if (contentLength == 0L && source.size() != 0L) throw IOException("Upload file size changed")
            if (releaseAtEof) source.close()
            return -1
        }
        val count = source.read(target)
        if (count <= 0 || count > remaining) throw IOException("Upload file size changed")
        remaining -= count
        if (remaining == 0L && source.size() != contentLength) throw IOException("Upload file size changed")
        return count
    }

    @Synchronized
    override fun rewind() {
        if (closed) throw IOException("Upload closed")
        if (releaseAtEof) {
            channel?.close()
            channel = null
        } else {
            channel?.position(0L)
        }
        remaining = contentLength
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        if (channel != null) channel?.close() else descriptor?.close()
    }

    private data class FileIdentity(val device: Long, val inode: Long, val size: Long)
}
