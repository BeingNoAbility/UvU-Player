package io.github.beingnoability.uvuplayer.core.media

import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackQueueTest {
    @Test
    fun `播放队列保持当前项并移除认证头和递归引用`() {
        val media = (0 until 620).map { index ->
            PlayableMedia(
                url = "https://media.example.test/$index.mkv",
                headers = mapOf("Authorization" to "secret"),
                title = "第 ${index + 1} 集",
                sourceKind = MediaSourceKind.WEBDAV,
                mediaKey = "webdav:test:/$index.mkv",
            )
        }

        val current = media[610].withPlaybackQueue(media, currentIndex = 610, maxItems = 500)
        val queue = requireNotNull(current.playbackQueue)

        assertEquals(500, queue.items.size)
        assertEquals("webdav:test:/610.mkv", queue.items[queue.currentIndex].mediaKey)
        assertTrue(queue.items.all { it.headers.isEmpty() })
        assertTrue(queue.items.all { it.playbackQueue == null })
        assertNull(queue.items.first().playbackQueue)
    }

    @Test
    fun `VideoFileFilter 统一 18 种视频扩展名并排除顶级域名伪扩展`() {
        val allSupported = listOf(
            "a.mp4", "b.MKV", "c.webm", "d.avi", "e.mov", "f.flv", "g.m4v",
            "h.mpg", "i.mpeg", "j.m2ts", "k.ts", "l.mts", "m.vob", "n.ogv",
            "o.3gp", "p.wmv", "q.rm", "r.rmvb",
        )
        allSupported.forEach { name ->
            assertTrue(isVideoFile(name), "期望识别视频扩展名: $name")
        }

        listOf("example.com", "promo.tv", "site.cn", "domain.xyz", "subtitle.ass", "nodot", "trailing.")
            .forEach { name ->
                assertFalse(isVideoFile(name), "不应将非视频/域名误判为视频: $name")
            }
    }

    @Test
    fun `resolvePlayMediaWithQueue 复用 18 种视频扩展名过滤器`() = runBlocking {
        val fakeSource = object : MediaSource {
            override val kind: MediaSourceKind = MediaSourceKind.LOCAL
            override val displayName: String = "fake"
            override suspend fun listFolder(path: String): List<MediaEntry> = emptyList()
            override suspend fun resolvePlayMedia(entry: MediaEntry): PlayableMedia =
                PlayableMedia(url = entry.path, title = entry.name, sourceKind = MediaSourceKind.LOCAL, mediaKey = entry.path)
            override suspend fun testConnection(): Boolean = true
            override suspend fun readTextFile(path: String): String? = null
            override suspend fun downloadToFile(path: String, dest: File, maxBytes: Long): Boolean = false
            override suspend fun deleteFile(path: String): Boolean = false
            override fun close() = Unit
        }
        val current = MediaEntry("01.mp4", "/01.mp4", isDirectory = false)
        val entries = listOf(
            MediaEntry("folder.mp4", "/folder.mp4", isDirectory = true),
            current,
            MediaEntry("02.rmvb", "/02.rmvb", isDirectory = false),
            MediaEntry("03.3gp", "/03.3gp", isDirectory = false),
            MediaEntry("04.ogv", "/04.ogv", isDirectory = false),
            MediaEntry("05.mts", "/05.mts", isDirectory = false),
            MediaEntry("mirror.tv", "/mirror.tv", isDirectory = false),
            MediaEntry("02.ass", "/02.ass", isDirectory = false),
        )

        val resolved = fakeSource.resolvePlayMediaWithQueue(current, entries)
        val titles = resolved.playbackQueue?.items?.map { it.title }.orEmpty()
        assertEquals(listOf("01.mp4", "02.rmvb", "03.3gp", "04.ogv", "05.mts"), titles)
    }
}
