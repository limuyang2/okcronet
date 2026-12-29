/*
 * Adapted from OkHttp PublicSuffixDatabase, Copyright (C) 2017 Square, Inc.
 * Licensed under the Apache License, Version 2.0 (Apache-2.0).
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * publicsuffixes.bin is the unmodified PublicSuffixDatabase.list from OkHttp 5.5.1.
 * The data from https://publicsuffix.org/list/public_suffix_list.dat is subject
 * to the Mozilla Public License, v. 2.0 (MPL-2.0). https://mozilla.org/MPL/2.0/
 */
package okcronet.http

import java.io.DataInputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.IDN
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.logging.Logger

internal class PublicSuffixDatabase(
    private val open: () -> InputStream? = {
        PublicSuffixDatabase::class.java.getResourceAsStream("/okcronet-psl/publicsuffixes.bin")
    }
) {
    private class Rules(val suffixes: ByteArray, val exceptions: ByteArray)

    private val rules by lazy {
        var interrupted = Thread.interrupted()
        try {
            try {
                readRules()
            } catch (e: Exception) {
                if (e !is InterruptedIOException && e !is InterruptedException) throw e
                interrupted = true
                Thread.interrupted()
                readRules()
            }
        } catch (_: Exception) {
            Logger.getLogger("OkCronet").warning("Public suffix list unavailable, domain cookies disabled")
            null
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun readRules(): Rules {
        val data = ByteArray(132_737)
        DataInputStream(checkNotNull(open())).use {
            it.readFully(data)
            check(it.read() == -1)
        }
        check(MessageDigest.getInstance("SHA-256").digest(data).toHexString() == SHA256)
        val input = ByteBuffer.wrap(data)
        fun readList() = ByteArray(input.int).also { input.get(it) }
        return Rules(readList(), readList())
    }

    fun getEffectiveTldPlusOne(domain: String): String? {
        val host = domain.removeSuffix(".")
        if (':' in host || host.canParseAsIpAddress() || '.' !in host) return null
        val list = rules ?: return null
        val labels = host.split('.')
        var suffix = IDN.toUnicode(host).lowercase()
        // Search longest first. An exception names the registrable domain itself.
        for (i in 0 until labels.lastIndex) {
            val parent = suffix.substringAfter('.')
            val wildcard = list.suffixes.containsRule("*.$parent")
            if (wildcard && list.exceptions.containsRule(suffix)) {
                return labels.drop(i).joinToString(".")
            }
            if (wildcard || list.suffixes.containsRule(suffix)) {
                return if (i == 0) null else labels.drop(i - 1).joinToString(".")
            }
            suffix = parent
        }
        return labels.takeLast(2).joinToString(".")
    }

    private fun ByteArray.containsRule(rule: String): Boolean {
        val key = rule.toByteArray()
        val newline = '\n'.code.toByte()
        var low = 0
        var high = size
        while (low < high) {
            var start = (low + high) ushr 1
            while (start > low && this[start - 1] != newline) start--
            var end = start
            while (end < size && this[end] != newline) end++
            var cmp = key.size - (end - start)
            for (i in 0 until minOf(key.size, end - start)) {
                val diff = (key[i].toInt() and 255) - (this[start + i].toInt() and 255)
                if (diff != 0) {
                    cmp = diff
                    break
                }
            }
            when {
                cmp < 0 -> high = start
                cmp > 0 -> low = end + 1
                else -> return true
            }
        }
        return false
    }

    companion object {
        private const val SHA256 = "c75ab827afd7ffff59a51b14729c25dbfc3b45237eb40ccf02bec7b7d44304a4"
        private val instance = PublicSuffixDatabase()

        fun get() = instance
    }
}
