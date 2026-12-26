package io.github.beingnoability.uvuplayer.core.io

import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.platform.DisplayHdrCapabilities
import io.github.beingnoability.uvuplayer.smb.AndroidSmbClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.net.HttpURLConnection
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaByteSourceAndLoopbackTest {

    private class CountingByteSource(private val data: ByteArray) : MediaByteSource {
        var delegateReadCalls: Int = 0
            private set

        override val length: Long get() = data.size.toLong()

        override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
            delegateReadCalls++
            if (offset >= data.size) return -1
            val n = minOf(count, data.size - offset.toInt())
            System.arraycopy(data, offset.toInt(), buffer, dstOffset, n)
            return n
        }

        override fun close() = Unit
    }

    @Test
    fun `PrefetchingMediaByteSource 在窗口内往返 Seek 命中缓存不重发底层读`() {
        val payload = ByteArray(1024 * 1024) { (it % 251).toByte() }
        val backing = CountingByteSource(payload)
        PrefetchingMediaByteSource(backing, windowBytes = 512 * 1024, chunkBytes = 128 * 1024).use { src ->
            val buf1 = ByteArray(4096)
            assertEquals(4096, src.readAt(0L, buf1, 0, 4096))
            assertContentEquals(payload.copyOfRange(0, 4096), buf1)
            val readsAfterFirst = backing.delegateReadCalls

            // 在已预读窗口内前后往返（模拟 EBML/Cues 探测）
            val buf2 = ByteArray(4096)
            assertEquals(4096, src.readAt(65536L, buf2, 0, 4096))
            assertContentEquals(payload.copyOfRange(65536, 65536 + 4096), buf2)

            val buf3 = ByteArray(2048)
            assertEquals(2048, src.readAt(1024L, buf3, 0, 2048))
            assertContentEquals(payload.copyOfRange(1024, 3072), buf3)

            assertEquals(readsAfterFirst, backing.delegateReadCalls)
        }
    }

    @Test
    fun `LoopbackRangeBridge 正确校验 Token 并支持 HEAD、Range 206、416 与有序章节 m3u`() {
        val payload = ByteArray(200_000) { ((it * 7) % 256).toByte() }
        LoopbackRangeBridge().use { bridge ->
            val url = bridge.registerEntry("ep01.mkv", "video/x-matroska") {
                CountingByteSource(payload)
            }
            bridge.registerEntry("op.mkv", "video/x-matroska") {
                CountingByteSource(payload.copyOfRange(0, 1024))
            }

            // 错误 Token 返回 403
            val badConn = URI("http://127.0.0.1:${bridge.port}/wrongtoken/ep01.mkv").toURL()
                .openConnection() as HttpURLConnection
            assertEquals(403, badConn.responseCode)
            badConn.disconnect()

            // HEAD 返回总长和 Accept-Ranges
            val headConn = URI(url).toURL().openConnection() as HttpURLConnection
            headConn.requestMethod = "HEAD"
            assertEquals(200, headConn.responseCode)
            assertEquals("bytes", headConn.getHeaderField("Accept-Ranges"))
            assertEquals(payload.size.toString(), headConn.getHeaderField("Content-Length"))
            headConn.disconnect()

            // Range 206 校验精确字节
            val rangeConn = URI(url).toURL().openConnection() as HttpURLConnection
            rangeConn.setRequestProperty("Range", "bytes=1000-4999")
            assertEquals(206, rangeConn.responseCode)
            assertEquals("bytes 1000-4999/${payload.size}", rangeConn.getHeaderField("Content-Range"))
            val body = rangeConn.inputStream.use { it.readBytes() }
            assertContentEquals(payload.copyOfRange(1000, 5000), body)
            rangeConn.disconnect()

            // 越界 Range 返回 416
            val oobConn = URI(url).toURL().openConnection() as HttpURLConnection
            oobConn.setRequestProperty("Range", "bytes=999999-")
            assertEquals(416, oobConn.responseCode)
            oobConn.disconnect()

            // 有序章节临时 m3u 包含同目录 URL 并在 close 后自动删除
            val tmpDir = File(System.getProperty("java.io.tmpdir"), "uvu_loopback_test_${System.nanoTime()}")
            val m3u = bridge.writeOrderedChaptersPlaylist(tmpDir, listOf("ep01.mkv", "op.mkv"))
            assertTrue(m3u.isFile)
            val m3uText = m3u.readText()
            assertTrue(m3uText.contains(bridge.urlFor("ep01.mkv")))
            assertTrue(m3uText.contains(bridge.urlFor("op.mkv")))
            bridge.close()
            assertFalse(m3u.exists())
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `LoopbackRangeBridge 安全隔离来源工厂抛出的未受检异常并返回准确 HTTP 状态码`() {
        val okPayload = ByteArray(1024) { it.toByte() }
        LoopbackRangeBridge().use { bridge ->
            val missingSafUrl = bridge.registerEntry("missing_saf.mkv") {
                throw IllegalArgumentException("Failed to determine if child: java.io.FileNotFoundException: Missing file")
            }
            val fnfUrl = bridge.registerEntry("missing_fnf.mkv") {
                throw FileNotFoundException("No such file")
            }
            val deniedUrl = bridge.registerEntry("denied.mkv") {
                throw SecurityException("SAF permission revoked")
            }
            val brokenUrl = bridge.registerEntry("broken.mkv") {
                throw IllegalStateException("Unexpected factory failure")
            }
            val healthyUrl = bridge.registerEntry("healthy.mkv") {
                CountingByteSource(okPayload)
            }

            fun getCode(u: String): Int {
                val conn = URI(u).toURL().openConnection() as HttpURLConnection
                return try {
                    conn.responseCode
                } finally {
                    conn.disconnect()
                }
            }

            assertEquals(404, getCode(missingSafUrl))
            assertEquals(404, getCode(fnfUrl))
            assertEquals(403, getCode(deniedUrl))
            assertEquals(502, getCode(brokenUrl))
            // 经历多种异常后工作线程与桥接器仍完全健康
            assertEquals(200, getCode(healthyUrl))
        }
    }

    @Test
    fun `parseRangeHeader 正确覆盖开放区间、闭区间、后缀区间与越界`() {
        assertEquals(0L..99L, LoopbackRangeBridge.parseRangeHeader("bytes=0-99", 1000L))
        assertEquals(500L..999L, LoopbackRangeBridge.parseRangeHeader("bytes=500-", 1000L))
        assertEquals(900L..999L, LoopbackRangeBridge.parseRangeHeader("bytes=-100", 1000L))
        assertEquals(950L..999L, LoopbackRangeBridge.parseRangeHeader("bytes=950-5000", 1000L))
        assertNull(LoopbackRangeBridge.parseRangeHeader("bytes=1000-", 1000L))
        assertNull(LoopbackRangeBridge.parseRangeHeader("bytes=500-100", 1000L))
    }

    @Test
    fun `AndroidSmbClient 乐观签名策略与服务器要求缓存生效`() {
        AndroidSmbClient.clearSigningCacheForTest()
        val conn = SmbConnection(id = "c1", name = "NAS", host = "nas.local", share = "media", username = "u", password = "p")
        assertFalse(AndroidSmbClient.shouldStartWithSigning(conn))
        assertTrue(AndroidSmbClient.isSigningRequiredError(RuntimeException("STATUS_ACCESS_DENIED signing required")))
        AndroidSmbClient.markConnectionRequiresSigning(conn)
        assertTrue(AndroidSmbClient.shouldStartWithSigning(conn))
        AndroidSmbClient.clearSigningCacheForTest()

        val encrypted = conn.copy(requireEncryption = true)
        assertTrue(AndroidSmbClient.shouldStartWithSigning(encrypted))
    }

    @Test
    fun `DisplayHdrCapabilities 精准区分 DV Profile 5 7 8 能力`() {
        val tv = DisplayHdrCapabilities(
            supportsHdr10 = true,
            supportsDolbyVisionDisplay = true,
            supportedDvProfiles = setOf(5, 8),
        )
        assertTrue(tv.hasDolbyVisionDecoder)
        assertTrue(tv.canDecodeDv5Hardware)
        assertTrue(tv.canDecodeDv81Hardware)
        assertFalse(tv.canDecodeDv7Hardware)

        val sdrPhone = DisplayHdrCapabilities()
        assertFalse(sdrPhone.hasDolbyVisionDecoder)
        assertFalse(sdrPhone.supportsAnyHdr)
    }
}
