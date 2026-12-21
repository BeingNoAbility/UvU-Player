package io.github.beingnoability.uvuplayer.util

import java.security.MessageDigest
import java.util.Base64

interface Md5Accumulator {
    fun update(bytes: ByteArray, offset: Int, length: Int)
    fun hexDigest(): String
}

interface Sha256Accumulator {
    fun update(bytes: ByteArray, offset: Int, length: Int)
    fun hexDigest(): String
}

object Crypto {
    fun sha256Base64(data: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(digest)
    }

    fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    fun md5Accumulator(): Md5Accumulator = object : Md5Accumulator {
        private val md = MessageDigest.getInstance("MD5")
        override fun update(bytes: ByteArray, offset: Int, length: Int) {
            if (length > 0) md.update(bytes, offset, length)
        }
        override fun hexDigest(): String = md.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256Accumulator(): Sha256Accumulator = object : Sha256Accumulator {
        private val md = MessageDigest.getInstance("SHA-256")
        override fun update(bytes: ByteArray, offset: Int, length: Int) {
            if (length > 0) md.update(bytes, offset, length)
        }
        override fun hexDigest(): String = md.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
