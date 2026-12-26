package io.github.beingnoability.uvuplayer.ext.danmaku.android

import android.content.Context
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.platform.StorageSnapshot
import io.github.beingnoability.uvuplayer.core.security.SecretStorage
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItemCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuManualMatchMode
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchContext
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchHit
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchOrigin
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchOutcome
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMode
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSource
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceCapabilities
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuTimelineDensity
import io.github.beingnoability.uvuplayer.ext.danmaku.MatchOriginKind
import io.github.beingnoability.uvuplayer.ext.identity.MatchConfidence
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.settings.LocalizedText
import io.github.beingnoability.uvuplayer.extension.DefaultSessionSignalBus
import io.github.beingnoability.uvuplayer.extension.ExtensionHostServices
import io.github.beingnoability.uvuplayer.extension.ExtensionHttpClientProvider
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.extension.MediaPlaybackContext
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot
import io.github.beingnoability.uvuplayer.extension.SessionSignalBus
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DanmakuPayloadCacheAndDensityTest {

    private class FakeStorage : Storage {
        val map = LinkedHashMap<String, Any?>()
        override suspend fun readSnapshot(): StorageSnapshot = StorageSnapshot(map.toMap())
        override suspend fun getString(key: String, default: String?): String? = map[key] as? String ?: default
        override suspend fun putString(key: String, value: String) { map[key] = value }
        override suspend fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
        override suspend fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override suspend fun getInt(key: String, default: Int): Int = map[key] as? Int ?: default
        override suspend fun putInt(key: String, value: Int) { map[key] = value }
        override suspend fun remove(key: String) { map.remove(key) }
    }

    private class FakeSecretStorage : SecretStorage {
        val map = LinkedHashMap<String, String>()
        override suspend fun getString(key: String): String? = map[key]
        override suspend fun putString(key: String, value: String) { map[key] = value }
        override suspend fun remove(key: String) { map.remove(key) }
    }

    private object DummyHttpProvider : ExtensionHttpClientProvider {
        override fun createStrictClient(followRedirects: Boolean, proxyUrl: String?): HttpClient = error("unused")
        override fun createOriginScopedTlsClient(insecureOriginUrls: Set<String>, followRedirects: Boolean, proxyUrl: String?): HttpClient = error("unused")
    }

    private fun fakeContext(): Context = object : android.content.ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private fun sampleItems(
        sourceId: String = "remote_src",
        count: Int = 30,
        prefix: String = "dm",
    ): List<DanmakuItem> = (0 until count).map { idx ->
        DanmakuItem(
            timeSec = 2.0 + idx * 3.0,
            mode = if (idx % 5 == 0) DanmakuMode.TOP else DanmakuMode.SCROLL,
            colorRgb = if (idx % 2 == 0) 0xFFFFFF else 0xFF4081,
            text = "$prefix-$idx",
            sourceId = sourceId,
            fontSize = if (idx % 3 == 0) 25 else null,
        )
    }

    @Test
    fun `payload cache atomic gzip round-trip uses flat sha256 filename and refuses local source`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-dm-cache-rt").toFile()
        try {
            val cache = DanmakuPayloadCache(dir, ioDispatcher = Dispatchers.Unconfined)
            val items = sampleItems(sourceId = "dandanplay", count = 5)
            val traversalId = "../../etc/passwd?token=abc"

            cache.put("dandanplay", traversalId, items, persistHistory = true)

            val file = cache.cacheFileFor("dandanplay", traversalId)
            assertEquals(dir.canonicalFile, file.parentFile?.canonicalFile)
            assertTrue(file.name.matches(Regex("^[0-9a-f]{32}\\.dm\\.gz$")), "Unexpected cache filename: ${file.name}")
            assertTrue(file.isFile)
            assertTrue(dir.listFiles().orEmpty().none { it.name.contains(".tmp.") })

            val loaded = cache.get("dandanplay", traversalId, persistHistory = true)
            assertEquals(items, loaded)

            // Local source must never be written or read
            cache.put(LOCAL_DANMAKU_SOURCE_ID, "sidecar:a.xml", sampleItems(LOCAL_DANMAKU_SOURCE_ID, 3), persistHistory = true)
            assertFalse(cache.cacheFileFor(LOCAL_DANMAKU_SOURCE_ID, "sidecar:a.xml").exists())
            assertNull(cache.get(LOCAL_DANMAKU_SOURCE_ID, "sidecar:a.xml", persistHistory = true))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `payload cache enforces 32 MiB constant and LRU eviction with hit touch`() = runBlocking<Unit> {
        assertEquals(32L * 1024L * 1024L, DanmakuPayloadCache.MAX_CACHE_BYTES)
        assertEquals(8 * 1024 * 1024, DanmakuPayloadCache.MAX_DECOMPRESSED_BYTES)
        assertEquals(14L * 24L * 3600L * 1000L, DanmakuPayloadCache.DEFAULT_TTL_MS)

        val dir = Files.createTempDirectory("uvu-dm-cache-lru").toFile()
        try {
            val clock = AtomicLong(100_000L)
            // Measure single entry gzipped size using distinct high-entropy texts
            val probeCache = DanmakuPayloadCache(dir, nowMillis = { clock.get() }, ioDispatcher = Dispatchers.Unconfined)
            val itemsA = (0 until 200).map { i ->
                DanmakuItem(i * 0.5, DanmakuMode.SCROLL, 0xFFFFFF, "alpha_${i}_${(i * 7919) % 100003}", "src")
            }
            val itemsB = (0 until 200).map { i ->
                DanmakuItem(i * 0.5, DanmakuMode.SCROLL, 0xFFFFFF, "bravo_${i}_${(i * 6151) % 100003}", "src")
            }
            val itemsC = (0 until 200).map { i ->
                DanmakuItem(i * 0.5, DanmakuMode.SCROLL, 0xFFFFFF, "charlie_${i}_${(i * 4999) % 100003}", "src")
            }
            probeCache.put("src", "epA", itemsA, persistHistory = true)
            val singleSize = probeCache.sizeBytes()
            assertTrue(singleSize > 500L)
            probeCache.clearAll()

            // Budget fits 2 entries comfortably but not 3
            val budget = (singleSize * 24L) / 10L
            val lruCache = DanmakuPayloadCache(
                cacheDir = dir,
                maxCacheBytes = budget,
                nowMillis = { clock.get() },
                ioDispatcher = Dispatchers.Unconfined,
            )

            clock.set(1_000_000L)
            lruCache.put("src", "epA", itemsA, persistHistory = true)
            clock.set(1_004_000L)
            lruCache.put("src", "epB", itemsB, persistHistory = true)

            // Hit epA at t=1_008_000 so epB becomes the least-recently-used entry
            clock.set(1_008_000L)
            assertEquals(200, lruCache.get("src", "epA", persistHistory = true)?.size)

            // Putting epC triggers eviction of epB while keeping touched epA and new epC
            clock.set(1_012_000L)
            lruCache.put("src", "epC", itemsC, persistHistory = true)

            assertTrue(lruCache.sizeBytes() <= budget, "Cache size ${lruCache.sizeBytes()} must stay within budget $budget")
            assertNotNull(lruCache.get("src", "epA", persistHistory = true), "Recently touched epA must survive LRU eviction")
            assertNull(lruCache.get("src", "epB", persistHistory = true), "Least-recently-used epB must be evicted")
            assertNotNull(lruCache.get("src", "epC", persistHistory = true), "Newly inserted epC must be present")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `payload cache rejects 8 MiB gzip bomb, corrupt bytes, and bad schema version while deleting bad files`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-dm-cache-bomb").toFile()
        try {
            val cache = DanmakuPayloadCache(dir, ioDispatcher = Dispatchers.Unconfined)

            // 1. Gzip bomb: VALID JSON envelope padded past 8 MiB decompressed cap (~15 KiB on disk)
            // Using valid JSON guarantees rejection comes strictly from the 8 MiB decompressed byte guard, not JSON syntax error.
            val bombFile = cache.cacheFileFor("src", "bomb")
            val validHeader = """{"schemaVersion":1,"cachedAtMs":${System.currentTimeMillis()},"items":[{"t":1.0,"m":1,"c":16777215,"x":"bomb"}]}"""
            GZIPOutputStream(FileOutputStream(bombFile)).use { gzip ->
                gzip.write(validHeader.toByteArray(Charsets.UTF_8))
                val spaces = ByteArray(64 * 1024) { ' '.code.toByte() }
                // 136 * 64 KiB = 8.5 MiB > 8 MiB (trailing JSON whitespace parses cleanly if cap is bypassed)
                repeat(136) { gzip.write(spaces) }
            }
            assertTrue(bombFile.isFile)
            assertTrue(bombFile.length() < 64 * 1024, "Compressed bomb should be small on disk: ${bombFile.length()}")
            assertNull(cache.get("src", "bomb", persistHistory = true), "Gzip bomb > 8 MiB must be rejected")
            assertFalse(bombFile.exists(), "Rejected gzip bomb file must be automatically deleted")

            // 2. Corrupt non-gzip bytes
            val corruptFile = cache.cacheFileFor("src", "corrupt")
            corruptFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05))
            assertNull(cache.get("src", "corrupt", persistHistory = true))
            assertFalse(corruptFile.exists(), "Corrupt cache file must be automatically deleted")

            // 3. Unsupported schemaVersion
            val badSchemaFile = cache.cacheFileFor("src", "bad_schema")
            GZIPOutputStream(FileOutputStream(badSchemaFile)).use { gzip ->
                gzip.write("""{"schemaVersion":99,"cachedAtMs":${System.currentTimeMillis()},"items":[{"t":1.0,"m":1,"c":16777215,"x":"hi"}]}""".toByteArray())
            }
            assertNull(cache.get("src", "bad_schema", persistHistory = true))
            assertFalse(badSchemaFile.exists(), "Unsupported schemaVersion file must be deleted")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `payload cache enforces 14 day TTL expiry and refuses read and write when persistHistory is false`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-dm-cache-ttl-priv").toFile()
        try {
            val clock = AtomicLong(10_000_000L)
            val cache = DanmakuPayloadCache(dir, nowMillis = { clock.get() }, ioDispatcher = Dispatchers.Unconfined)
            val items = sampleItems("dandanplay", 4)

            cache.put("dandanplay", "ep1", items, persistHistory = true)

            // persistHistory = false MUST refuse reading even an existing cached entry
            assertNull(cache.get("dandanplay", "ep1", persistHistory = false))

            // persistHistory = false MUST refuse writing any new entry to disk
            cache.put("dandanplay", "ep_incognito", items, persistHistory = false)
            assertFalse(cache.cacheFileFor("dandanplay", "ep_incognito").exists())
            assertNull(cache.get("dandanplay", "ep_incognito", persistHistory = true))

            // Valid just before 14-day TTL boundary
            clock.set(10_000_000L + DanmakuPayloadCache.DEFAULT_TTL_MS - 1_000L)
            assertEquals(4, cache.get("dandanplay", "ep1", persistHistory = true)?.size)

            // Expired past 14-day TTL -> returns null and deletes file
            clock.set(10_000_000L + DanmakuPayloadCache.DEFAULT_TTL_MS + 1_000L)
            assertNull(cache.get("dandanplay", "ep1", persistHistory = true))
            assertFalse(cache.cacheFileFor("dandanplay", "ep1").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `DanmakuBindingStore userTimeOffsetSec round-trip, clamping, legacy backward-compat, and uvubak excludes payload cache`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-dm-binding-offset").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val kv = InMemorySourceKeyValueStore()
            val bindingStore = DanmakuBindingStore(kv)
            val mediaKey = "smb:s1:/Anime/OffsetShow/01.mkv"

            // Legacy JSON without userTimeOffsetSec deserializes cleanly with null offset
            val legacyJson = """
                {
                  "schemaVersion": 1,
                  "episodeBindings": {
                    "dandanplay|$mediaKey": {
                      "sourceId": "dandanplay",
                      "itemId": "10001",
                      "seriesId": "500",
                      "seriesTitle": "OffsetShow",
                      "itemTitle": "Ep 1",
                      "originKind": "FINGERPRINT",
                      "updatedAtMs": 1000,
                      "manual": true,
                      "explicitlyEmpty": false
                    }
                  },
                  "folderBindings": {}
                }
            """.trimIndent()
            bindingStore.mergeImportBackupJson(legacyJson)
            val legacyLoaded = assertNotNull(bindingStore.loadEpisode("dandanplay", mediaKey))
            assertNull(legacyLoaded.userTimeOffsetSec)

            // Clamping & zero-epsilon normalization (0.0 stays explicit 0.0; only null / non-finite become null)
            bindingStore.updateEpisodeOffset("dandanplay", mediaKey, 99.5)
            assertEquals(60.0, bindingStore.loadEpisode("dandanplay", mediaKey)?.userTimeOffsetSec)
            bindingStore.updateEpisodeOffset("dandanplay", mediaKey, -120.0)
            assertEquals(-60.0, bindingStore.loadEpisode("dandanplay", mediaKey)?.userTimeOffsetSec)
            bindingStore.updateEpisodeOffset("dandanplay", mediaKey, 0.04)
            assertEquals(0.0, bindingStore.loadEpisode("dandanplay", mediaKey)?.userTimeOffsetSec)
            bindingStore.updateEpisodeOffset("dandanplay", mediaKey, -0.04)
            assertEquals(0.0, bindingStore.loadEpisode("dandanplay", mediaKey)?.userTimeOffsetSec)
            bindingStore.updateEpisodeOffset("dandanplay", mediaKey, Double.NaN)
            assertNull(bindingStore.loadEpisode("dandanplay", mediaKey)?.userTimeOffsetSec)
            bindingStore.updateEpisodeOffset("dandanplay", mediaKey, Double.POSITIVE_INFINITY)
            assertNull(bindingStore.loadEpisode("dandanplay", mediaKey)?.userTimeOffsetSec)
            bindingStore.updateEpisodeOffset("dandanplay", mediaKey, 0.0)
            assertEquals(0.0, bindingStore.loadEpisode("dandanplay", mediaKey)?.userTimeOffsetSec)
            bindingStore.updateEpisodeOffset("dandanplay", mediaKey, null)
            assertNull(bindingStore.loadEpisode("dandanplay", mediaKey)?.userTimeOffsetSec)
            bindingStore.updateEpisodeOffset("dandanplay", mediaKey, -2.5)
            assertEquals(-2.5, bindingStore.loadEpisode("dandanplay", mediaKey)?.userTimeOffsetSec)

            // Store payload cache separately and verify exportBackupData includes userTimeOffsetSec + showTimelineDensity
            // while NEVER including cached danmaku payload text
            val payloadCache = DanmakuPayloadCache(File(dir, "payload_cache"), ioDispatcher = Dispatchers.Unconfined)
            payloadCache.put(
                sourceId = "dandanplay",
                itemId = "10001",
                items = listOf(DanmakuItem(5.0, DanmakuMode.SCROLL, 0xFFFFFF, "SECRET_CACHED_PAYLOAD_TEXT", "dandanplay")),
                persistHistory = true,
            )

            val services = ExtensionHostServices(
                appContext = fakeContext(),
                storage = FakeStorage(),
                secretStorage = FakeSecretStorage(),
                appFilesDir = dir,
                httpClientProvider = DummyHttpProvider,
            )
            val settingsStore = DanmakuExtensionSettingsStore(services.storage, scope)
            settingsStore.ensureLoaded()
            settingsStore.update { it.copy(showTimelineDensity = false) }
            val registry = DanmakuSourceRegistry(services, services.sharedProxyUrlFlow)

            val backup = registry.exportBackupData(settingsStore, bindingStore, includeSecrets = false)
            assertEquals("false", backup.settings["dm_show_timeline_density"])
            val opaque = assertNotNull(backup.opaquePayloadJson)
            assertTrue(opaque.contains("-2.5"), "Backup must carry userTimeOffsetSec")
            assertFalse(opaque.contains("SECRET_CACHED_PAYLOAD_TEXT"), "Payload cache text must NEVER be exported into backup")

            // Import into fresh stores restores both showTimelineDensity and userTimeOffsetSec
            val restoredStorage = FakeStorage()
            val restoredSettings = DanmakuExtensionSettingsStore(restoredStorage, scope)
            restoredSettings.ensureLoaded()
            val restoredBindings = DanmakuBindingStore(InMemorySourceKeyValueStore())
            registry.importBackupData(restoredSettings, restoredBindings, backup, includeSecrets = false)

            assertFalse(restoredSettings.state.value.showTimelineDensity)
            assertEquals(-2.5, restoredBindings.loadEpisode("dandanplay", mediaKey)?.userTimeOffsetSec)
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `DanmakuSessionController wires payload cache hit and force refresh, offset priority and debounce, incognito guard, and timelineDensityBuckets`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-dm-ctrl-v13").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val fetchCalls = AtomicInteger(0)
            var remotePrefix = "v1"
            val remoteSrc = object : DanmakuSource {
                override val sourceId: String = "mock_remote"
                override val displayName: LocalizedText = LocalizedText("MockRemote", "模拟远端")
                override val defaultPriority: Int = 10
                override val capabilities: DanmakuSourceCapabilities = DanmakuSourceCapabilities(
                    manualMatchMode = DanmakuManualMatchMode.SINGLE_STEP_ITEM_SEARCH,
                    supportsOfficialShift = true,
                )

                override suspend fun autoMatch(context: DanmakuMatchContext): DanmakuMatchOutcome =
                    DanmakuMatchOutcome(
                        hit = DanmakuMatchHit(
                            sourceId = sourceId,
                            itemId = "ep_42",
                            seriesTitle = "DensityShow",
                            itemTitle = "Ep 1",
                            shiftSec = 4,
                            origin = DanmakuMatchOrigin(MatchOriginKind.FINGERPRINT),
                        ),
                    )

                override suspend fun fetchDanmaku(itemId: String): Result<List<DanmakuItem>> {
                    fetchCalls.incrementAndGet()
                    return Result.success(sampleItems(sourceId = sourceId, count = 30, prefix = "$remotePrefix:$itemId"))
                }
            }

            val services = ExtensionHostServices(
                appContext = fakeContext(),
                storage = FakeStorage(),
                secretStorage = FakeSecretStorage(),
                appFilesDir = dir,
                httpClientProvider = DummyHttpProvider,
            )
            val settingsStore = DanmakuExtensionSettingsStore(services.storage, scope)
            settingsStore.ensureLoaded()
            val bindingStore = DanmakuBindingStore(InMemorySourceKeyValueStore())
            val payloadCache = DanmakuPayloadCache(File(dir, "payload_cache"), ioDispatcher = Dispatchers.Unconfined)
            val registry = DanmakuSourceRegistry(services, services.sharedProxyUrlFlow, extraSources = listOf(remoteSrc))

            fun createSession(persistHistory: Boolean, durationMs: Long): Pair<ExtensionPlayerSession, MutableStateFlow<PlaybackStatusSnapshot>> {
                val playbackFlow = MutableStateFlow(PlaybackStatusSnapshot(isPlaying = true, isPaused = false, durationMs = durationMs))
                val session = object : ExtensionPlayerSession {
                    override val context: Context = fakeContext()
                    override val media: MediaPlaybackContext = MediaPlaybackContext(
                        mediaKey = "smb:s1:/Anime/DensityShow/01.mkv",
                        fileName = "01.mkv",
                        urlOrPath = "smb://host/Anime/DensityShow/01.mkv",
                        stableRemoteKey = "smb:s1:/Anime/DensityShow/01.mkv",
                        sourceKind = ExtensionSourceKind.SMB,
                        logicalPath = "Anime/DensityShow/01.mkv",
                        persistHistory = persistHistory,
                    )
                    override val signalBus: SessionSignalBus = DefaultSessionSignalBus()
                    override val positionMs: StateFlow<Long> = MutableStateFlow(0L)
                    override val playbackState: StateFlow<PlaybackStatusSnapshot> = playbackFlow
                    override val seekEvents: Flow<Long> = MutableSharedFlow()
                    override val isTvDevice: Boolean = false
                    override fun seekTo(targetPositionMs: Long) {}
                    override fun showToast(message: String) {}
                    override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {}
                }
                return session to playbackFlow
            }

            // Session 1: Cold load hits network once, writes payload cache, uses officialShift=4.0, computes 96 density buckets
            val (session1, playback1) = createSession(persistHistory = true, durationMs = 120_000L)
            val ctrl1 = DanmakuSessionController(
                session = session1,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                payloadCache = payloadCache,
                densityDispatcher = Dispatchers.Unconfined,
                offsetPersistDebounceMs = 20L,
            )
            try {
                assertEquals(1, fetchCalls.get())
                assertEquals(30, ctrl1.entries.size)
                assertEquals(4.0, ctrl1.activeConfig.timeOffsetSec)
                val initialBuckets = ctrl1.timelineDensityBuckets.value
                assertEquals(DanmakuTimelineDensity.DEFAULT_BUCKET_COUNT, initialBuckets.size)
                assertTrue(initialBuckets.any { it > 0f })

                // Toggling overlay OFF clears timelineDensityBuckets immediately; toggling ON restores 96 buckets
                ctrl1.toggleOverlay()
                assertEquals(0, ctrl1.timelineDensityBuckets.value.size)
                ctrl1.toggleOverlay()
                assertEquals(DanmakuTimelineDensity.DEFAULT_BUCKET_COUNT, ctrl1.timelineDensityBuckets.value.size)

                // Disabling showTimelineDensity setting clears timelineDensityBuckets immediately; re-enabling restores
                settingsStore.update { it.copy(showTimelineDensity = false) }
                assertEquals(0, ctrl1.timelineDensityBuckets.value.size)
                settingsStore.update { it.copy(showTimelineDensity = true) }
                assertEquals(DanmakuTimelineDensity.DEFAULT_BUCKET_COUNT, ctrl1.timelineDensityBuckets.value.size)

                // Duration below threshold clears buckets; valid duration restores
                playback1.value = playback1.value.copy(durationMs = 10_000L)
                assertEquals(0, ctrl1.timelineDensityBuckets.value.size)
                playback1.value = playback1.value.copy(durationMs = 120_000L)
                assertEquals(DanmakuTimelineDensity.DEFAULT_BUCKET_COUNT, ctrl1.timelineDensityBuckets.value.size)

                // User adjusts offset to -3.5 -> debounced persistence writes to bindingStore
                ctrl1.updateConfig(ctrl1.activeConfig.copy(timeOffsetSec = -3.5))
                delay(80L)
                assertEquals(-3.5, bindingStore.loadEpisode("mock_remote", session1.media.mediaKey)?.userTimeOffsetSec)
            } finally {
                ctrl1.release()
            }

            // Session 2: Warm reload hits payload cache (ZERO network calls!) and prioritizes userTimeOffsetSec (-3.5) over shiftSec (4)
            val (session2, _) = createSession(persistHistory = true, durationMs = 120_000L)
            val ctrl2 = DanmakuSessionController(
                session = session2,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                payloadCache = payloadCache,
                densityDispatcher = Dispatchers.Unconfined,
                offsetPersistDebounceMs = 20L,
            )
            try {
                assertEquals(1, fetchCalls.get(), "Warm session must load danmaku from offline payload cache without network call")
                assertEquals(30, ctrl2.entries.size)
                assertTrue(ctrl2.entries.first().text.startsWith("v1:ep_42"))
                assertEquals(-3.5, ctrl2.activeConfig.timeOffsetSec, "Persisted userTimeOffsetSec must override shiftSec")

                // Force refresh via resetManualClearAndRematch bypasses payload cache and overwrites cached payload
                remotePrefix = "v2"
                ctrl2.resetManualClearAndRematch()
                assertEquals(2, fetchCalls.get(), "Force refresh must bypass payload cache read")
                assertTrue(ctrl2.entries.first().text.startsWith("v2:ep_42"))
                val refreshedCached = assertNotNull(payloadCache.get("mock_remote", "ep_42", persistHistory = true))
                assertTrue(refreshedCached.first().text.startsWith("v2:ep_42"))

                // Manual selection bypasses cache read and overwrites cache on fetch success
                remotePrefix = "v3"
                ctrl2.applyManualSelection(
                    remoteSrc,
                    DanmakuItemCandidate(itemId = "ep_42", seriesTitle = "DensityShow", title = "Ep 1"),
                )
                assertEquals(3, fetchCalls.get(), "Manual selection must bypass payload cache read")
                assertTrue(ctrl2.entries.first().text.startsWith("v3:ep_42"))
                val manualCached = assertNotNull(payloadCache.get("mock_remote", "ep_42", persistHistory = true))
                assertTrue(manualCached.first().text.startsWith("v3:ep_42"))
            } finally {
                ctrl2.release()
            }

            // Session 3: persistHistory = false bypasses payload cache read/write AND never persists offset edits
            val (incognitoSession, _) = createSession(persistHistory = false, durationMs = 120_000L)
            val ctrl3 = DanmakuSessionController(
                session = incognitoSession,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                payloadCache = payloadCache,
                densityDispatcher = Dispatchers.Unconfined,
                offsetPersistDebounceMs = 10L,
            )
            try {
                remotePrefix = "v4_incognito"
                assertEquals(4, fetchCalls.get(), "persistHistory=false must not read payload cache")
                ctrl3.updateConfig(ctrl3.activeConfig.copy(timeOffsetSec = 9.0))
                delay(50L)
                // Existing persisted offset (-3.5) and cached payload (v3) must remain untouched
                assertEquals(-3.5, bindingStore.loadEpisode("mock_remote", session1.media.mediaKey)?.userTimeOffsetSec)
                val cachedStillV3 = assertNotNull(payloadCache.get("mock_remote", "ep_42", persistHistory = true))
                assertTrue(cachedStillV3.first().text.startsWith("v3:ep_42"))
            } finally {
                ctrl3.release()
            }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `DanmakuPlayerExtension registers danmaku_payload_cache bucket and clears payload cache on onMediaHistoryCleared`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-dm-ext-bucket").toFile()
        val prevHost = DanmakuPlayerExtension.hostServices
        val prevSettings = DanmakuPlayerExtension.settingsStore
        val prevKv = DanmakuPlayerExtension.cacheKvFile
        val prevBindings = DanmakuPlayerExtension.bindingStore
        val prevPayload = DanmakuPlayerExtension.payloadCache
        val prevReg = DanmakuPlayerExtension.sourceRegistry
        try {
            DanmakuPlayerExtension.hostServices = null
            DanmakuPlayerExtension.settingsStore = null
            DanmakuPlayerExtension.cacheKvFile = null
            DanmakuPlayerExtension.bindingStore = null
            DanmakuPlayerExtension.payloadCache = null
            DanmakuPlayerExtension.sourceRegistry = null

            val ext = DanmakuPlayerExtension()
            val services = ExtensionHostServices(
                appContext = fakeContext(),
                storage = FakeStorage(),
                secretStorage = FakeSecretStorage(),
                appFilesDir = dir,
                httpClientProvider = DummyHttpProvider,
            )
            ext.initialize(services)

            val payloadCache = assertNotNull(DanmakuPlayerExtension.payloadCache)
            payloadCache.put("dandanplay", "ep99", sampleItems("dandanplay", 5), persistHistory = true)
            assertTrue(payloadCache.sizeBytes() > 0L)

            val buckets = ext.storageCacheBuckets(fakeContext())
            val payloadBucket = assertNotNull(buckets.firstOrNull { it.id == "danmaku_payload_cache" })
            assertTrue(payloadBucket.includeInClearAll)
            assertFalse(payloadBucket.requiresConfirm)
            assertTrue(payloadBucket.computeSizeBytes() > 0L)

            payloadBucket.clear()
            assertEquals(0L, payloadBucket.computeSizeBytes())

            // Re-populate and verify onMediaHistoryCleared clears payload cache
            payloadCache.put("dandanplay", "ep100", sampleItems("dandanplay", 5), persistHistory = true)
            assertTrue(payloadCache.sizeBytes() > 0L)
            ext.onMediaHistoryCleared()
            val deadline = System.currentTimeMillis() + 2_000L
            while (payloadCache.sizeBytes() > 0L && System.currentTimeMillis() < deadline) {
                delay(20L)
            }
            assertEquals(0L, payloadCache.sizeBytes())
        } finally {
            DanmakuPlayerExtension.hostServices = prevHost
            DanmakuPlayerExtension.settingsStore = prevSettings
            DanmakuPlayerExtension.cacheKvFile = prevKv
            DanmakuPlayerExtension.bindingStore = prevBindings
            DanmakuPlayerExtension.payloadCache = prevPayload
            DanmakuPlayerExtension.sourceRegistry = prevReg
            dir.deleteRecursively()
        }
    }

    @Test
    fun `explicit userTimeOffsetSec 0_0 overrides official shiftSec 3_0 while null falls back to shiftSec 3_0`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-dm-zero-vs-null").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val remoteSrc = object : DanmakuSource {
                override val sourceId: String = "shift_src"
                override val displayName: LocalizedText = LocalizedText("ShiftSrc", "偏移源")
                override val defaultPriority: Int = 10
                override val capabilities: DanmakuSourceCapabilities = DanmakuSourceCapabilities(
                    manualMatchMode = DanmakuManualMatchMode.SINGLE_STEP_ITEM_SEARCH,
                    supportsOfficialShift = true,
                )

                override suspend fun autoMatch(context: DanmakuMatchContext): DanmakuMatchOutcome =
                    DanmakuMatchOutcome(
                        hit = DanmakuMatchHit(
                            sourceId = sourceId,
                            itemId = "ep_shift_1",
                            seriesTitle = "ShiftShow",
                            itemTitle = "Ep 1",
                            shiftSec = 3,
                            origin = DanmakuMatchOrigin(MatchOriginKind.EXTERNAL_ID),
                        ),
                    )

                override suspend fun fetchDanmaku(itemId: String): Result<List<DanmakuItem>> =
                    Result.success(sampleItems(sourceId = sourceId, count = 5, prefix = "shift:$itemId"))
            }

            val services = ExtensionHostServices(
                appContext = fakeContext(),
                storage = FakeStorage(),
                secretStorage = FakeSecretStorage(),
                appFilesDir = dir,
                httpClientProvider = DummyHttpProvider,
            )
            val settingsStore = DanmakuExtensionSettingsStore(services.storage, scope)
            settingsStore.ensureLoaded()
            val bindingStore = DanmakuBindingStore(InMemorySourceKeyValueStore())
            val registry = DanmakuSourceRegistry(services, services.sharedProxyUrlFlow, extraSources = listOf(remoteSrc))

            fun createStructuredSession(): ExtensionPlayerSession = object : ExtensionPlayerSession {
                override val context: Context = fakeContext()
                override val media: MediaPlaybackContext = MediaPlaybackContext(
                    mediaKey = "smb:s1:/Anime/ShiftShow/01.mkv",
                    fileName = "01.mkv",
                    urlOrPath = "smb://host/Anime/ShiftShow/01.mkv",
                    stableRemoteKey = "smb:s1:/Anime/ShiftShow/01.mkv",
                    sourceKind = ExtensionSourceKind.SMB,
                    logicalPath = "Anime/ShiftShow/01.mkv",
                    metadataBag = PlaybackMetadataBag(externalIds = mapOf("tmdb" to "12345"), episodeNumber = 1),
                    persistHistory = true,
                )
                override val signalBus: SessionSignalBus = DefaultSessionSignalBus()
                override val positionMs: StateFlow<Long> = MutableStateFlow(0L)
                override val playbackState: StateFlow<PlaybackStatusSnapshot> = MutableStateFlow(PlaybackStatusSnapshot())
                override val seekEvents: Flow<Long> = MutableSharedFlow()
                override val isTvDevice: Boolean = false
                override fun seekTo(targetPositionMs: Long) {}
                override fun showToast(message: String) {}
                override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {}
            }

            // Session 1: unset userTimeOffsetSec (null) must fall back to official hit.shiftSec = 3.0
            val session1 = createStructuredSession()
            val ctrl1 = DanmakuSessionController(
                session = session1,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                offsetPersistDebounceMs = 0L,
                persistScope = persistScope,
            )
            try {
                assertNull(bindingStore.loadEpisode("shift_src", session1.media.mediaKey)?.userTimeOffsetSec)
                assertEquals(3.0, ctrl1.officialShiftSec)
                assertEquals(3.0, ctrl1.activeConfig.timeOffsetSec)

                // User explicitly resets offset to 0.0s -> persisted as 0.0 (not null!)
                ctrl1.updateConfig(ctrl1.activeConfig.copy(timeOffsetSec = 0.0))
                assertEquals(0.0, ctrl1.activeConfig.timeOffsetSec)
                assertEquals(0.0, bindingStore.loadEpisode("shift_src", session1.media.mediaKey)?.userTimeOffsetSec)
            } finally {
                ctrl1.release()
            }

            // Session 2: re-match returns official hit.shiftSec = 3, but explicit userTimeOffsetSec = 0.0 MUST override it
            val session2 = createStructuredSession()
            val ctrl2 = DanmakuSessionController(
                session = session2,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                offsetPersistDebounceMs = 0L,
                persistScope = persistScope,
            )
            try {
                assertEquals(3.0, ctrl2.officialShiftSec)
                assertEquals(0.0, ctrl2.activeConfig.timeOffsetSec, "Explicit 0.0 user offset must override official shiftSec=3.0")
                assertEquals(0.0, bindingStore.loadEpisode("shift_src", session2.media.mediaKey)?.userTimeOffsetSec)

                // Force re-match still honors explicit 0.0
                ctrl2.resetManualClearAndRematch()
                assertEquals(0.0, ctrl2.activeConfig.timeOffsetSec)
            } finally {
                ctrl2.release()
            }

            // Clearing userTimeOffsetSec back to null restores fallback to official hit.shiftSec = 3.0
            bindingStore.updateEpisodeOffset("shift_src", session2.media.mediaKey, null)
            assertNull(bindingStore.loadEpisode("shift_src", session2.media.mediaKey)?.userTimeOffsetSec)
            val session3 = createStructuredSession()
            val ctrl3 = DanmakuSessionController(
                session = session3,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                offsetPersistDebounceMs = 0L,
                persistScope = persistScope,
            )
            try {
                assertEquals(3.0, ctrl3.activeConfig.timeOffsetSec, "Unset null userTimeOffsetSec must fall back to official shiftSec=3.0")
            } finally {
                ctrl3.release()
            }
        } finally {
            persistScope.cancel()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `DanmakuSessionController release flushes pending 500ms debounced offset on persistScope before scope cancellation`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-dm-release-flush").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val remoteSrc = object : DanmakuSource {
                override val sourceId: String = "flush_src"
                override val displayName: LocalizedText = LocalizedText("FlushSrc", "刷盘源")
                override val defaultPriority: Int = 10
                override val capabilities: DanmakuSourceCapabilities = DanmakuSourceCapabilities()

                override suspend fun autoMatch(context: DanmakuMatchContext): DanmakuMatchOutcome =
                    DanmakuMatchOutcome(
                        hit = DanmakuMatchHit(
                            sourceId = sourceId,
                            itemId = "ep_flush_1",
                            seriesTitle = "FlushShow",
                            itemTitle = "Ep 1",
                            origin = DanmakuMatchOrigin(MatchOriginKind.FINGERPRINT),
                        ),
                    )

                override suspend fun fetchDanmaku(itemId: String): Result<List<DanmakuItem>> =
                    Result.success(sampleItems(sourceId = sourceId, count = 5, prefix = "flush:$itemId"))
            }

            val services = ExtensionHostServices(
                appContext = fakeContext(),
                storage = FakeStorage(),
                secretStorage = FakeSecretStorage(),
                appFilesDir = dir,
                httpClientProvider = DummyHttpProvider,
            )
            val settingsStore = DanmakuExtensionSettingsStore(services.storage, scope)
            settingsStore.ensureLoaded()
            val bindingStore = DanmakuBindingStore(InMemorySourceKeyValueStore())
            val registry = DanmakuSourceRegistry(services, services.sharedProxyUrlFlow, extraSources = listOf(remoteSrc))

            fun createSession(persistHistory: Boolean): ExtensionPlayerSession = object : ExtensionPlayerSession {
                override val context: Context = fakeContext()
                override val media: MediaPlaybackContext = MediaPlaybackContext(
                    mediaKey = "smb:s1:/Anime/FlushShow/01.mkv",
                    fileName = "01.mkv",
                    urlOrPath = "smb://host/Anime/FlushShow/01.mkv",
                    stableRemoteKey = "smb:s1:/Anime/FlushShow/01.mkv",
                    sourceKind = ExtensionSourceKind.SMB,
                    logicalPath = "Anime/FlushShow/01.mkv",
                    persistHistory = persistHistory,
                )
                override val signalBus: SessionSignalBus = DefaultSessionSignalBus()
                override val positionMs: StateFlow<Long> = MutableStateFlow(0L)
                override val playbackState: StateFlow<PlaybackStatusSnapshot> = MutableStateFlow(PlaybackStatusSnapshot())
                override val seekEvents: Flow<Long> = MutableSharedFlow()
                override val isTvDevice: Boolean = false
                override fun seekTo(targetPositionMs: Long) {}
                override fun showToast(message: String) {}
                override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {}
            }

            // 1. User adjusts offset and exits immediately (< 500ms debounce) -> release() flushes on persistScope
            val session = createSession(persistHistory = true)
            val ctrl = DanmakuSessionController(
                session = session,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.IO,
                offsetPersistDebounceMs = DanmakuSessionController.DEFAULT_OFFSET_PERSIST_DEBOUNCE_MS,
                persistScope = persistScope,
            )
            ctrl.runFallbackChainLocked(preferredSourceId = null)
            assertEquals("flush_src", ctrl.activeSourceId)
            assertNotNull(bindingStore.loadEpisode("flush_src", session.media.mediaKey))

            ctrl.updateConfig(ctrl.activeConfig.copy(timeOffsetSec = 4.5))
            assertNull(
                bindingStore.loadEpisode("flush_src", session.media.mediaKey)?.userTimeOffsetSec,
                "Debounced 500ms job must not have persisted yet before release()",
            )

            ctrl.release()
            persistScope.coroutineContext[Job]!!.children.toList().forEach { it.join() }

            assertEquals(
                4.5,
                bindingStore.loadEpisode("flush_src", session.media.mediaKey)?.userTimeOffsetSec,
                "release() must flush pending debounced offset via persistScope",
            )

            // Second release() is safe and idempotent
            ctrl.release()

            // 2. Incognito (persistHistory = false) must NEVER flush pending offset on release()
            val incognitoSession = createSession(persistHistory = false)
            val incognitoCtrl = DanmakuSessionController(
                session = incognitoSession,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.IO,
                offsetPersistDebounceMs = DanmakuSessionController.DEFAULT_OFFSET_PERSIST_DEBOUNCE_MS,
                persistScope = persistScope,
            )
            incognitoCtrl.runFallbackChainLocked(preferredSourceId = null)
            assertEquals("flush_src", incognitoCtrl.activeSourceId)
            incognitoCtrl.updateConfig(incognitoCtrl.activeConfig.copy(timeOffsetSec = -9.0))
            incognitoCtrl.release()
            persistScope.coroutineContext[Job]!!.children.toList().forEach { it.join() }

            assertEquals(
                4.5,
                bindingStore.loadEpisode("flush_src", session.media.mediaKey)?.userTimeOffsetSec,
                "Incognito session release() must not overwrite persisted episode offset",
            )
        } finally {
            persistScope.cancel()
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `probeHintRescue persists episode binding row when persistHistory is true so updateEpisodeOffset succeeds`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-dm-hint-rescue-bind").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val rescueSrc = object : DanmakuSource {
                override val sourceId: String = "rescue_src"
                override val displayName: LocalizedText = LocalizedText("RescueSrc", "线索源")
                override val defaultPriority: Int = 10
                override val capabilities: DanmakuSourceCapabilities = DanmakuSourceCapabilities()

                override suspend fun autoMatch(context: DanmakuMatchContext): DanmakuMatchOutcome =
                    DanmakuMatchOutcome()

                override suspend fun matchFromHints(context: DanmakuMatchContext): DanmakuMatchOutcome =
                    if (context.externalHints["series_title"] == "HintShow") {
                        DanmakuMatchOutcome(
                            hit = DanmakuMatchHit(
                                sourceId = sourceId,
                                itemId = "ep_hint_7",
                                seriesId = "series_hint",
                                seriesTitle = "HintShow",
                                itemTitle = "Ep 7",
                                origin = DanmakuMatchOrigin(MatchOriginKind.HINT_RESCUE),
                                confidence = MatchConfidence.HIGH,
                            ),
                        )
                    } else {
                        DanmakuMatchOutcome()
                    }

                override suspend fun fetchDanmaku(itemId: String): Result<List<DanmakuItem>> =
                    Result.success(sampleItems(sourceId = sourceId, count = 4, prefix = "hint:$itemId"))
            }

            val services = ExtensionHostServices(
                appContext = fakeContext(),
                storage = FakeStorage(),
                secretStorage = FakeSecretStorage(),
                appFilesDir = dir,
                httpClientProvider = DummyHttpProvider,
            )
            val settingsStore = DanmakuExtensionSettingsStore(services.storage, scope)
            settingsStore.ensureLoaded()
            val bindingStore = DanmakuBindingStore(InMemorySourceKeyValueStore())
            val registry = DanmakuSourceRegistry(services, services.sharedProxyUrlFlow, extraSources = listOf(rescueSrc))

            fun createSession(mediaKey: String, persistHistory: Boolean): Pair<ExtensionPlayerSession, DefaultSessionSignalBus> {
                val bus = DefaultSessionSignalBus()
                val session = object : ExtensionPlayerSession {
                    override val context: Context = fakeContext()
                    override val media: MediaPlaybackContext = MediaPlaybackContext(
                        mediaKey = mediaKey,
                        fileName = "07.mkv",
                        urlOrPath = "smb://host/Anime/HintShow/07.mkv",
                        stableRemoteKey = mediaKey,
                        sourceKind = ExtensionSourceKind.SMB,
                        logicalPath = "Anime/HintShow/07.mkv",
                        persistHistory = persistHistory,
                    )
                    override val signalBus: SessionSignalBus = bus
                    override val positionMs: StateFlow<Long> = MutableStateFlow(0L)
                    override val playbackState: StateFlow<PlaybackStatusSnapshot> = MutableStateFlow(PlaybackStatusSnapshot())
                    override val seekEvents: Flow<Long> = MutableSharedFlow()
                    override val isTvDevice: Boolean = false
                    override fun seekTo(targetPositionMs: Long) {}
                    override fun showToast(message: String) {}
                    override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {}
                }
                return session to bus
            }

            // 1. persistHistory = true: hint rescue creates DanmakuEpisodeBinding so subsequent offset edits persist
            val mediaKey = "smb:s1:/Anime/HintShow/07.mkv"
            val (session, bus) = createSession(mediaKey, persistHistory = true)
            val ctrl = DanmakuSessionController(
                session = session,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                offsetPersistDebounceMs = 500L,
                persistScope = persistScope,
            )
            try {
                assertTrue(ctrl.entries.isEmpty())
                assertNull(bindingStore.loadEpisode("rescue_src", mediaKey))

                bus.publish("ext_meta", mapOf("series_title" to "HintShow"))

                assertEquals(4, ctrl.entries.size)
                val binding = assertNotNull(
                    bindingStore.loadEpisode("rescue_src", mediaKey),
                    "probeHintRescue must create DanmakuEpisodeBinding when persistHistory=true",
                )
                assertEquals("ep_hint_7", binding.itemId)
                assertEquals(MatchOriginKind.HINT_RESCUE.name, binding.originKind)
                assertFalse(binding.manual)

                // Subsequent user offset edit persists onto the binding row created by probeHintRescue
                ctrl.updateConfig(ctrl.activeConfig.copy(timeOffsetSec = -1.5))
            } finally {
                ctrl.release()
            }
            assertEquals(-1.5, bindingStore.loadEpisode("rescue_src", mediaKey)?.userTimeOffsetSec)

            // 2. persistHistory = false: hint rescue still displays danmaku in memory without creating a binding row
            val incognitoKey = "smb:s1:/Anime/HintShow/07_incognito.mkv"
            val (incognitoSession, incognitoBus) = createSession(incognitoKey, persistHistory = false)
            val incognitoCtrl = DanmakuSessionController(
                session = incognitoSession,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                offsetPersistDebounceMs = 0L,
                persistScope = persistScope,
            )
            try {
                incognitoBus.publish("ext_meta", mapOf("series_title" to "HintShow"))
                assertEquals(4, incognitoCtrl.entries.size)
                assertNull(bindingStore.loadEpisode("rescue_src", incognitoKey))
            } finally {
                incognitoCtrl.release()
            }
        } finally {
            persistScope.cancel()
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
