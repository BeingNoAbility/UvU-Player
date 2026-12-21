package io.github.beingnoability.uvuplayer.playback

import io.github.beingnoability.uvuplayer.ui.player.ThumbnailCaptureGate
import io.github.beingnoability.uvuplayer.ui.player.computeThumbnailDimensions
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackThumbnailStoreTest {

    @Test
    fun `原子落盘 体积统计 单个删除 全量清空 与孤儿裁剪均准确更新 version`() {
        val dir = Files.createTempDirectory("uvu-thumb-store-test").toFile()
        try {
            val store = PlaybackThumbnailStore(thumbDir = dir)
            assertEquals(0L, store.version.value)
            assertEquals(0L, store.totalBytes())

            val bytesA = ByteArray(1024) { 0x1A }
            val bytesB = ByteArray(2048) { 0x2B }
            assertTrue(store.saveEncodedBytesSync("webdav:c1:/ep1.mkv", bytesA))
            assertTrue(store.saveEncodedBytesSync("smb:s1:ep2.mkv", bytesB))
            assertEquals(2L, store.version.value)
            assertEquals(3072L, store.totalBytes())
            assertTrue(store.fileFor("webdav:c1:/ep1.mkv").isFile)

            // 残留未完成 .part 文件不计入 totalBytes
            val stalePart = File(dir, "stale.jpg.123.part").apply {
                writeBytes(ByteArray(500))
                setLastModified(1_000L)
            }
            val freshPart = File(dir, "fresh.jpg.456.part").apply {
                writeBytes(ByteArray(500))
                setLastModified(System.currentTimeMillis())
            }
            assertEquals(3072L, store.totalBytes())

            // pruneOrphans 仅删除不在全量记录中的 .jpg 与过期 .part，保留有效记录与在途 .part
            val pruned = store.pruneOrphans(
                validMediaKeys = listOf("webdav:c1:/ep1.mkv"),
                stalePartCutoffMs = 10_000L,
            )
            assertEquals(2, pruned) // smb:s1:ep2.mkv + stalePart
            assertTrue(store.fileFor("webdav:c1:/ep1.mkv").exists())
            assertFalse(store.fileFor("smb:s1:ep2.mkv").exists())
            assertFalse(stalePart.exists())
            assertTrue(freshPart.exists())
            assertEquals(1024L, store.totalBytes())
            assertEquals(3L, store.version.value)

            // delete 单个键
            store.delete("webdav:c1:/ep1.mkv")
            assertEquals(0L, store.totalBytes())
            assertEquals(4L, store.version.value)

            // deleteAll 清空所有文件
            assertTrue(store.saveEncodedBytesSync("local:/a.mp4", bytesA))
            assertEquals(1024L, store.totalBytes())
            store.deleteAll()
            assertEquals(0L, store.totalBytes())
            assertTrue(dir.listFiles().isNullOrEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `computeThumbnailDimensions 按比例缩放最大宽 480px 且小图不放大`() {
        assertEquals(480 to 270, computeThumbnailDimensions(1920, 1080))
        assertEquals(480 to 270, computeThumbnailDimensions(3840, 2160))
        assertEquals(320 to 240, computeThumbnailDimensions(320, 240))
        assertEquals(480 to 1, computeThumbnailDimensions(4800, 1))
    }

    @Test
    fun `ThumbnailCaptureGate 强制单飞 12s 防抖 与切集或大幅 Seek 刷新`() {
        val gate = ThumbnailCaptureGate(minIntervalMs = 12_000L)

        // 首次立即放行，在途期间拒绝并发（单飞）
        assertTrue(gate.tryAcquire("k1", positionMs = 3_500L, nowMs = 10_000L))
        assertFalse(gate.tryAcquire("k1", positionMs = 4_000L, nowMs = 10_500L, force = true))
        gate.onFinished("k1", positionMs = 3_500L, nowMs = 10_100L, succeeded = true)
        assertTrue(gate.hasCaptured("k1"))

        // 12s 内常规触发被防抖拦截
        assertFalse(gate.tryAcquire("k1", positionMs = 8_000L, nowMs = 20_000L, force = false))
        // 超过 12s 放行
        assertTrue(gate.tryAcquire("k1", positionMs = 15_000L, nowMs = 22_200L, force = false))
        gate.onFinished("k1", positionMs = 15_000L, nowMs = 22_300L, succeeded = true)

        // 大幅 Seek (>=15s 且距上次 >=1.5s) 允许刷新
        assertTrue(gate.tryAcquire("k1", positionMs = 120_000L, nowMs = 24_000L, force = false))
        gate.onFinished("k1", positionMs = 120_000L, nowMs = 24_100L, succeeded = true)

        // 切集 (k2) 立即放行不受 k1 冷却影响
        assertTrue(gate.tryAcquire("k2", positionMs = 0L, nowMs = 24_200L, force = false))
        gate.onFinished("k2", positionMs = 0L, nowMs = 24_300L, succeeded = true)
    }
}
