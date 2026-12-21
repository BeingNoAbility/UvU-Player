package io.github.beingnoability.uvuplayer.plugin.internal

import java.security.MessageDigest
import java.util.Base64

interface PluginMd5Accumulator {
    fun update(bytes: ByteArray, offset: Int, length: Int)
    fun hexDigest(): String
}

interface PluginSha256Accumulator {
    fun update(bytes: ByteArray, offset: Int, length: Int)
    fun hexDigest(): String
}

internal object PluginCrypto {
    fun sha256Base64(data: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(data.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(digest)
    }

    fun md5Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(bytes)
        return digest.toLowerHex()
    }

    fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.toLowerHex()
    }

    fun md5Accumulator(): PluginMd5Accumulator = object : PluginMd5Accumulator {
        private val digest = MessageDigest.getInstance("MD5")
        override fun update(bytes: ByteArray, offset: Int, length: Int) = digest.update(bytes, offset, length)
        override fun hexDigest(): String = digest.digest().toLowerHex()
    }

    fun sha256Accumulator(): PluginSha256Accumulator = object : PluginSha256Accumulator {
        private val digest = MessageDigest.getInstance("SHA-256")
        override fun update(bytes: ByteArray, offset: Int, length: Int) = digest.update(bytes, offset, length)
        override fun hexDigest(): String = digest.digest().toLowerHex()
    }
}

private val HEX_CHARS = "0123456789abcdef".toCharArray()

private fun ByteArray.toLowerHex(): String {
    val chars = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        chars[i * 2] = HEX_CHARS[v ushr 4]
        chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
    }
    return String(chars)
}
