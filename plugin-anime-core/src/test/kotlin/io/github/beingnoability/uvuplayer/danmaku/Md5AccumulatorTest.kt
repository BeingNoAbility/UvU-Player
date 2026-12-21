package io.github.beingnoability.uvuplayer.danmaku

import io.github.beingnoability.uvuplayer.plugin.internal.PluginCrypto
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 流式 MD5 累加器测试: 验证分块流式结果与整块/已知向量一致。
 */
class Md5AccumulatorTest {

    @Test
    fun `流式逐字节分块结果等于 RFC 1321 已知向量`() {
        // MD5("abc") = 900150983cd24fb0d6963f7d28e17f72
        val bytes = "abc".encodeToByteArray()
        val accumulator = PluginCrypto.md5Accumulator()
        // 逐字节分块, 覆盖 update(offset, length) 的边界组合
        for (i in bytes.indices) accumulator.update(bytes, i, 1)
        assertEquals("900150983cd24fb0d6963f7d28e17f72", accumulator.hexDigest())
    }

    @Test
    fun `流式变长分块与整块 md5Hex 一致`() {
        val bytes = Random(42).nextBytes(300_000)
        val bulk = PluginCrypto.md5Hex(bytes)
        val accumulator = PluginCrypto.md5Accumulator()
        var offset = 0
        var chunk = 4096
        while (offset < bytes.size) {
            val length = minOf(chunk, bytes.size - offset)
            accumulator.update(bytes, offset, length)
            offset += length
            chunk = if (chunk == 4096) 7919 else 4096 // 变长分块, 覆盖非对齐边界
        }
        assertEquals(bulk, accumulator.hexDigest())
    }
}
