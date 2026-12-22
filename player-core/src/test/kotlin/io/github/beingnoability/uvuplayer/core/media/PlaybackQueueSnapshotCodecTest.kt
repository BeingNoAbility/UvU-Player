package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.extension.ExternalIdKeys
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackQueueSnapshotCodecTest {

    private fun makeItem(index: Int, extraTitlePad: String = ""): PlayableMedia = PlayableMedia(
        url = "https://nas.example.test/anime/show/S01E${"%03d".format(index + 1)}.mkv",
        headers = mapOf("Authorization" to "Basic secret-$index"),
        title = "第${index + 1}话 $extraTitlePad",
        sourceKind = MediaSourceKind.WEBDAV,
        providerId = "WEBDAV",
        mediaKey = "webdav:conn1:/anime/show/S01E${"%03d".format(index + 1)}.mkv",
        fileSizeBytes = 1024L * 1024L * (index + 1),
        metadataBag = PlaybackMetadataBag(
            externalIds = mapOf(
                ExternalIdKeys.TMDB to "12345",
                ExternalIdKeys.BANGUMI to "400602",
            ),
            seriesTitle = "葬送的芙莉莲",
            episodeNumber = index + 1,
            episodeOffset = 0,
            sourceProviderId = "WEBDAV",
        ),
    )

    @Test
    fun `260 episode queue encodes centered sliding window within 64 KiB, strips headers, and preserves metadataBag`() {
        val items = List(260) { i -> makeItem(i, extraTitlePad = "长标题测试填充内容".repeat(4)) }
        val centerIndex = 130
        val queue = PlaybackQueue(items = items, currentIndex = centerIndex)

        val encoded = PlaybackQueueSnapshotCodec.encode(queue)
        assertNotNull(encoded)
        val byteLen = encoded.toByteArray(Charsets.UTF_8).size
        assertTrue(byteLen <= PlaybackQueueSnapshotCodec.MAX_SNAPSHOT_BYTES, "encoded bytes=$byteLen exceeded 64KiB")
        assertFalse(encoded.contains("Authorization"), "headers must be stripped")
        assertFalse(encoded.contains("secret-"), "credentials must not appear in snapshot")

        val decoded = PlaybackQueueSnapshotCodec.decode(encoded)
        assertNotNull(decoded)
        assertTrue(decoded.items.size > 50, "260-episode queue must keep large centered window, got ${decoded.items.size}")
        assertTrue(decoded.items.size < items.size, "window should have trimmed beyond 64 KiB")

        val restoredCurrent = decoded.items[decoded.currentIndex]
        assertEquals(items[centerIndex].mediaKey, restoredCurrent.mediaKey)
        assertEquals(items[centerIndex].title, restoredCurrent.title)
        assertTrue(restoredCurrent.headers.isEmpty())
        assertEquals(400602L, restoredCurrent.metadataBag?.externalLongId(ExternalIdKeys.BANGUMI))
        assertEquals(12345L, restoredCurrent.metadataBag?.externalLongId(ExternalIdKeys.TMDB))
        assertEquals("葬送的芙莉莲", restoredCurrent.metadataBag?.seriesTitle)
        assertEquals(centerIndex + 1, restoredCurrent.metadataBag?.episodeNumber)

        // Verify symmetry around centerIndex
        val leftCount = decoded.currentIndex
        val rightCount = decoded.items.lastIndex - decoded.currentIndex
        assertTrue(kotlin.math.abs(leftCount - rightCount) <= 1, "expected balanced window: left=$leftCount right=$rightCount")
    }

    @Test
    fun `boundary currentIndex 0 expands rightward without collapsing to single item`() {
        val items = List(50) { makeItem(it) }
        val queue = PlaybackQueue(items = items, currentIndex = 0)
        val encoded = PlaybackQueueSnapshotCodec.encode(queue, maxBytes = 4096)
        assertNotNull(encoded)
        assertTrue(encoded.toByteArray(Charsets.UTF_8).size <= 4096)

        val decoded = PlaybackQueueSnapshotCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(0, decoded.currentIndex)
        assertTrue(decoded.items.size > 5, "expected multiple episodes preserved, got ${decoded.items.size}")
        assertEquals(items[0].mediaKey, decoded.items[0].mediaKey)
        assertEquals(items[1].mediaKey, decoded.items[1].mediaKey)
    }

    @Test
    fun `malformed json and single oversized item fail gracefully with null`() {
        assertNull(PlaybackQueueSnapshotCodec.decode(null))
        assertNull(PlaybackQueueSnapshotCodec.decode(""))
        assertNull(PlaybackQueueSnapshotCodec.decode("{broken"))
        assertNull(PlaybackQueueSnapshotCodec.decode("""{"currentIndex":5,"items":[]}"""))

        val huge = PlaybackQueue(items = listOf(makeItem(0, extraTitlePad = "X".repeat(5000))), currentIndex = 0)
        assertNull(PlaybackQueueSnapshotCodec.encode(huge, maxBytes = 128))
    }
}
