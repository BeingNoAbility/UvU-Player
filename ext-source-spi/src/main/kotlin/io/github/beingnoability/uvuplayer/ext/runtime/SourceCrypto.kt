package io.github.beingnoability.uvuplayer.ext.runtime

import java.security.MessageDigest
import java.util.Base64

public interface Md5Accumulator {
    public fun update(bytes: ByteArray, offset: Int, length: Int)
    public fun hexDigest(): String
}

public interface Sha256Accumulator {
    public fun update(bytes: ByteArray, offset: Int, length: Int)
    public fun hexDigest(): String
}

public object SourceCrypto {
    public fun sha256Base64(data: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(data.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(digest)
    }

    public fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).toLowerHex()

    public fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .toLowerHex()

    public fun md5Accumulator(): Md5Accumulator = object : Md5Accumulator {
        private val digest = MessageDigest.getInstance("MD5")
        override fun update(bytes: ByteArray, offset: Int, length: Int) = digest.update(bytes, offset, length)
        override fun hexDigest(): String = digest.digest().toLowerHex()
    }

    public fun sha256Accumulator(): Sha256Accumulator = object : Sha256Accumulator {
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
