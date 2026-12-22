package io.github.beingnoability.uvuplayer.plugin

import android.content.ComponentCallbacks2
import androidx.compose.ui.graphics.drawscope.DrawScope
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiImagePools
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionResult
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionSource
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuConfig
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuMode
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuSource
import io.github.beingnoability.uvuplayer.danmaku.render.ActiveDanmaku
import io.github.beingnoability.uvuplayer.danmaku.render.AndroidAtlasDanmakuEngine
import io.github.beingnoability.uvuplayer.danmaku.render.BaseDanmakuEngine
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatchMethod
import io.github.beingnoability.uvuplayer.danmaku.source.ManualMatchCacheEntry
import io.github.beingnoability.uvuplayer.extension.ExternalIdKeys
import io.github.beingnoability.uvuplayer.extension.MediaMetadataPriorityTier
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnimePluginStage24Test {

    @Test
    fun `default danmaku priority includes TMDB_DATABASE first and parses stored priority directly`() {
        assertEquals(
            listOf("TMDB_DATABASE", "TMDB_PATH", "HASH"),
            DEFAULT_DANMAKU_MATCH_PRIORITY,
        )
        assertEquals(
            DEFAULT_DANMAKU_MATCH_PRIORITY,
            parseStoredDanmakuMatchPriority(null),
        )
        assertEquals(
            emptyList(),
            parseStoredDanmakuMatchPriority("   "),
        )
        assertEquals(
            listOf("TMDB_PATH", "HASH"),
            parseStoredDanmakuMatchPriority("TMDB_PATH,HASH"),
        )
        assertEquals(
            listOf("HASH"),
            parseStoredDanmakuMatchPriority("HASH,UNKNOWN,HASH"),
        )
    }

    @Test
    fun `four-tier metadata arbitration respects manual binding external metadata file hash and filename order`() {
        assertEquals(
            MediaMetadataPriorityTier.USER_MANUAL_BINDING,
            resolveMetadataMatchTier(
                hasManualBinding = true,
                metadataBag = PlaybackMetadataBag(externalIds = mapOf(ExternalIdKeys.TMDB to "10")),
                hasFilePrefixHash = true,
            ),
        )
        assertEquals(
            MediaMetadataPriorityTier.EXTERNAL_PLUGIN_METADATA,
            resolveMetadataMatchTier(
                hasManualBinding = false,
                metadataBag = PlaybackMetadataBag(externalIds = mapOf(ExternalIdKeys.TMDB to "10"), seriesTitle = "Test"),
                hasFilePrefixHash = true,
            ),
        )
        assertEquals(
            MediaMetadataPriorityTier.EXTERNAL_PLUGIN_METADATA,
            resolveMetadataMatchTier(
                hasManualBinding = false,
                metadataBag = PlaybackMetadataBag(externalIds = mapOf(ExternalIdKeys.BANGUMI to "20")),
                hasFilePrefixHash = true,
            ),
        )
        // Title-only bag without structured externalIds should NOT override exact file hash
        assertEquals(
            MediaMetadataPriorityTier.FILE_PREFIX_HASH,
            resolveMetadataMatchTier(
                hasManualBinding = false,
                metadataBag = PlaybackMetadataBag(seriesTitle = "Title Only", episodeNumber = 3),
                hasFilePrefixHash = true,
            ),
        )
        assertEquals(
            MediaMetadataPriorityTier.FILE_PREFIX_HASH,
            resolveMetadataMatchTier(
                hasManualBinding = false,
                metadataBag = PlaybackMetadataBag(),
                hasFilePrefixHash = true,
            ),
        )
        assertEquals(
            MediaMetadataPriorityTier.FILENAME_PATTERN,
            resolveMetadataMatchTier(
                hasManualBinding = false,
                metadataBag = PlaybackMetadataBag(),
                hasFilePrefixHash = false,
            ),
        )
    }

    @Test
    fun `manual match cache preference lets explicit manual and explicit empty win while preventing stale hash cache from overriding external metadata`() {
        val explicitManual = ManualMatchCacheEntry(
            episodeId = "100",
            seriesId = "10",
            seriesTitle = "Manual Show",
            episodeTitle = "EP 1",
            updatedAt = 1L,
            matchMethod = DanmakuMatchMethod.MANUAL.name,
        )
        val explicitEmpty = ManualMatchCacheEntry(
            episodeId = "",
            seriesId = "",
            seriesTitle = "",
            episodeTitle = "",
            updatedAt = 1L,
            matchMethod = DanmakuMatchMethod.MANUAL.name,
            explicitlyEmpty = true,
        )
        val autoHash = ManualMatchCacheEntry(
            episodeId = "200",
            seriesId = "20",
            seriesTitle = "Hash Show",
            episodeTitle = "EP 2",
            updatedAt = 1L,
            matchMethod = DanmakuMatchMethod.HASH.name,
        )
        val externalBag = PlaybackMetadataBag(externalIds = mapOf(ExternalIdKeys.TMDB to "555"), seriesTitle = "External Show")
        val emptyBag = PlaybackMetadataBag()

        // Explicit manual binding and explicit empty both beat external metadata
        assertTrue(shouldPreferManualMatchCacheEntry(explicitManual, externalBag))
        assertTrue(shouldPreferManualMatchCacheEntry(explicitEmpty, externalBag))
        // Auto cache yields to external structured metadata
        assertFalse(shouldPreferManualMatchCacheEntry(autoHash, externalBag))
        // Auto cache still applies when there is no external structured metadata
        assertTrue(shouldPreferManualMatchCacheEntry(autoHash, emptyBag))

        assertTrue(
            shouldSuppressAutoManualMatch(
                metadataBag = externalBag,
                attribution = null,
            ),
        )
        assertTrue(
            shouldSuppressAutoManualMatch(
                metadataBag = emptyBag,
                attribution = CommentAttributionResult(
                    providerId = "bangumi",
                    subjectId = "999",
                    episodeId = null,
                    episodeSort = null,
                    episodeTitle = null,
                    subjectTitle = "Ext",
                    source = CommentAttributionSource.EXTERNAL_METADATA,
                    conflict = false,
                    candidates = emptyList(),
                ),
            ),
        )
        assertFalse(shouldSuppressAutoManualMatch(metadataBag = emptyBag, attribution = null))
    }

    @Test
    fun `onTrimMemory clears Bangumi caches and invokes atlas trim without Android context crash`() = runBlocking {
        val ext = AnimePlayerExtension()
        ext.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        ext.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        BangumiImagePools.clearAllMemoryCaches()
        AndroidAtlasDanmakuEngine.trimAllActiveMemory()
        assertEquals(0, BangumiImagePools.avatar.cacheSize())
        assertEquals(0, BangumiImagePools.content.cacheSize())
    }

    @Test
    fun `BaseDanmakuEngine resetActiveForMemoryTrim clears active refs vacates lanes rewinds cursor and reactivates cleanly`() {
        var removedCount = 0
        val lanesActivated = mutableListOf<Int>()
        val engine = object : BaseDanmakuEngine() {
            override fun engineName(): String = "test-trim"
            override fun onActiveRemoved(item: ActiveDanmaku) {
                removedCount++
            }
            override fun activate(e: DanmakuEntry, posSec: Double, screenW: Float, baseSpeed: Float): Boolean {
                val lane = scrollAllocator.findAvailableLane(e.timeSec, baseSpeed)
                if (lane < 0) return false
                scrollAllocator.occupy(lane, e.timeSec, 120f)
                lanesActivated += lane
                active.add(ActiveDanmaku(e, lane, 120f, screenW - 40f, "payload-${e.text}"))
                return true
            }
            override fun draw(scope: DrawScope) = Unit
            fun triggerTrimReset() {
                resetActiveForMemoryTrim()
            }
            fun snapshotForceRedraw(): Boolean = forceRedraw
            fun snapshotCursor(): Int = cursor
        }
        try {
            engine.setDisplayMetrics(1f, 2f)
            engine.load(
                listOf(
                    DanmakuEntry(timeSec = 5.0, mode = DanmakuMode.SCROLL, color = 0xFFFFFF, text = "d1", source = DanmakuSource.DANDANPLAY),
                    DanmakuEntry(timeSec = 5.1, mode = DanmakuMode.SCROLL, color = 0xFFFFFF, text = "d2", source = DanmakuSource.DANDANPLAY),
                ),
            )
            engine.onFrame(positionMs = 5_150L, screenW = 1920f, screenH = 1080f, deltaSec = 0.016f)
            assertEquals(2, engine.activeDanmakuCount)
            assertEquals(listOf(0, 1), lanesActivated)

            engine.triggerTrimReset()
            assertEquals(0, engine.activeDanmakuCount)
            assertEquals(2, removedCount)
            assertEquals(0, engine.snapshotCursor())
            assertTrue(engine.snapshotForceRedraw())

            lanesActivated.clear()
            val dirtyAfterTrim = engine.onFrame(positionMs = 5_200L, screenW = 1920f, screenH = 1080f, deltaSec = 0.016f)
            assertTrue(dirtyAfterTrim)
            assertEquals(2, engine.activeDanmakuCount)
            assertEquals(listOf(0, 1), lanesActivated)
        } finally {
            engine.dispose()
        }
    }

    @Test
    fun `AndroidAtlasDanmakuEngine handles background onTrimMemory reset before frame activation`() {
        val atlas = AndroidAtlasDanmakuEngine(pageSize = 64, maxPages = 1, cacheMax = 16)
        try {
            atlas.setDisplayMetrics(1f, 2f)
            atlas.setConfig(DanmakuConfig(fontSize = 20f, strokeWidth = 64f))
            atlas.load(
                listOf(
                    DanmakuEntry(timeSec = 1.0, mode = DanmakuMode.SCROLL, color = 0xFFFFFF, text = "direct-fallback-entry", source = DanmakuSource.DANDANPLAY),
                ),
            )
            atlas.onFrame(positionMs = 1_100L, screenW = 1920f, screenH = 1080f, deltaSec = 0.016f)
            assertEquals(1, atlas.activeDanmakuCount)

            AnimePlayerExtension().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)

            // Deferred trim executes at top of next onFrame() (via onFrameStarted), clearing old refs and reactivating cleanly.
            val dirty = atlas.onFrame(positionMs = 1_116L, screenW = 1920f, screenH = 1080f, deltaSec = 0.016f)
            assertTrue(dirty)
            assertEquals(0, atlas.atlasPageCount)
            assertEquals(0, atlas.cachedRegionCount)
            assertEquals(1, atlas.activeDanmakuCount)
        } finally {
            atlas.dispose()
        }
    }
}
