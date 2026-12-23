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
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSeriesCandidate
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSource
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceCapabilities
import io.github.beingnoability.uvuplayer.ext.danmaku.MatchOriginKind
import io.github.beingnoability.uvuplayer.ext.identity.MatchConfidence
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.settings.LocalizedText
import io.github.beingnoability.uvuplayer.extension.DefaultSessionSignalBus
import io.github.beingnoability.uvuplayer.extension.ExtensionHostServices
import io.github.beingnoability.uvuplayer.extension.ExtensionHttpClientProvider
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.extension.MediaFingerprintResult
import io.github.beingnoability.uvuplayer.extension.MediaPlaybackContext
import io.github.beingnoability.uvuplayer.extension.MediaWindowStreamer
import io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot
import io.github.beingnoability.uvuplayer.extension.SessionSignalBus
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DanmakuHostAndThirdPartySourceTest {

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

    /** Fake 第三方弹幕源：使用字符串 ID（如 `BV1xx`/`cid:999`）、单步直搜、零 16 MiB MD5 依赖。 */
    private class FakeThirdPartyDanmakuSource(
        override val sourceId: String,
        override val defaultPriority: Int,
        private val autoMatchItemId: String?,
        private val itemsById: Map<String, List<DanmakuItem>>,
        private val failFetchIds: Set<String> = emptySet(),
    ) : DanmakuSource {
        var autoMatchCalls = 0
        override val displayName: LocalizedText = LocalizedText(en = "Fake $sourceId", zh = "仿真源 $sourceId")
        override val capabilities: DanmakuSourceCapabilities = DanmakuSourceCapabilities(
            usesFingerprint = false,
            manualMatchMode = DanmakuManualMatchMode.SINGLE_STEP_ITEM_SEARCH,
            directIdPlaceholder = LocalizedText("BV/cid", "BV/cid"),
        )

        override suspend fun autoMatch(context: DanmakuMatchContext): DanmakuMatchOutcome {
            autoMatchCalls++
            val id = autoMatchItemId ?: return DanmakuMatchOutcome()
            return DanmakuMatchOutcome(
                hit = DanmakuMatchHit(
                    sourceId = sourceId,
                    itemId = id,
                    seriesTitle = "ThirdPartyShow",
                    itemTitle = id,
                    origin = DanmakuMatchOrigin(MatchOriginKind.METADATA_SEARCH),
                    publishedHints = mapOf("series_title" to "ThirdPartyShow"),
                ),
            )
        }

        override suspend fun fetchDanmaku(itemId: String): Result<List<DanmakuItem>> {
            if (itemId in failFetchIds) return Result.failure(RuntimeException("simulated network failure"))
            return Result.success(itemsById[itemId].orEmpty())
        }

        override suspend fun searchItems(keyword: String): Result<List<DanmakuItemCandidate>> =
            Result.success(itemsById.keys.map { DanmakuItemCandidate(itemId = it, seriesTitle = keyword, title = it) })
    }

    @Test
    fun `bili_xml golden fixture`() {
        val fixturesDir = listOf(File("spec/fixtures"), File("../spec/fixtures")).first { it.isDirectory }
        val root = Json.parseToJsonElement(File(fixturesDir, "bili_xml.json").readText(Charsets.UTF_8)).jsonObject
        for (elem in root["cases"]!!.jsonArray) {
            val c = elem.jsonObject
            val name = c["name"]!!.jsonPrimitive.content
            val parsed = BiliXmlParser.parse(c["xml"]!!.jsonPrimitive.content)
            val expected = c["expected"]!!.jsonArray
            assertEquals(expected.size, parsed.size, "$name size")
            expected.forEachIndexed { idx, expElem ->
                val e = expElem.jsonObject
                val got = parsed[idx]
                assertEquals(e["timeSec"]!!.jsonPrimitive.double, got.timeSec, "$name[$idx] timeSec")
                assertEquals(e["mode"]!!.jsonPrimitive.int, got.mode.code, "$name[$idx] mode")
                assertEquals(e["color"]!!.jsonPrimitive.int, got.colorRgb, "$name[$idx] color")
                assertEquals(e["text"]!!.jsonPrimitive.content, got.text, "$name[$idx] text")
            }
        }
    }

    @Test
    fun `FALLBACK_CHAIN short-circuits by priority, isolates source caches, honors domain MANUAL_EMPTY, and avoids zero-danmaku overwrite on fetch error`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-ext-dm-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var fingerprintCalls = 0
            val signalBus = DefaultSessionSignalBus()
            val fakeSession = object : ExtensionPlayerSession {
                override val context: Context = fakeContext()
                override val media: MediaPlaybackContext = MediaPlaybackContext(
                    mediaKey = "smb:s1:/Anime/ThirdPartyShow/01.mkv",
                    fileName = "01.mkv",
                    urlOrPath = "smb://host/Anime/ThirdPartyShow/01.mkv",
                    stableRemoteKey = "smb:s1:/Anime/ThirdPartyShow/01.mkv",
                    sourceKind = ExtensionSourceKind.SMB,
                    logicalPath = "Anime/ThirdPartyShow/01.mkv",
                )
                override val signalBus: SessionSignalBus = signalBus
                override suspend fun getOrComputeFingerprint(
                    cacheKey: String,
                    compute: suspend (MediaWindowStreamer) -> MediaFingerprintResult?,
                ): MediaFingerprintResult? {
                    fingerprintCalls++
                    return null
                }
                override val positionMs: StateFlow<Long> = MutableStateFlow(0L)
                override val playbackState: StateFlow<PlaybackStatusSnapshot> = MutableStateFlow(PlaybackStatusSnapshot())
                override val seekEvents: Flow<Long> = MutableSharedFlow()
                override val isTvDevice: Boolean = false
                override fun seekTo(targetPositionMs: Long) {}
                override fun showToast(message: String) {}
                override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {}
            }

            val srcA = FakeThirdPartyDanmakuSource(
                sourceId = "fake_alpha",
                defaultPriority = 20,
                autoMatchItemId = "BV1xx_cid999",
                itemsById = mapOf(
                    "BV1xx_cid999" to listOf(DanmakuItem(1.0, DanmakuMode.SCROLL, 0xFFFFFF, "from alpha", "fake_alpha")),
                ),
                failFetchIds = setOf("BV1_BROKEN"),
            )
            val srcB = FakeThirdPartyDanmakuSource(
                sourceId = "fake_beta",
                defaultPriority = 30,
                autoMatchItemId = "beta:42",
                itemsById = mapOf(
                    "beta:42" to listOf(DanmakuItem(2.0, DanmakuMode.TOP, 0xFF0000, "from beta", "fake_beta")),
                ),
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
            val bindingStore = DanmakuBindingStore(InMemorySourceKeyValueStore())
            val registry = DanmakuSourceRegistry(services, services.sharedProxyUrlFlow, extraSources = listOf(srcA, srcB))

            val ctrl = DanmakuSessionController(
                session = fakeSession,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )
            try {
                // 1. FALLBACK_CHAIN: srcA (priority 20) wins and short-circuits srcB (priority 30); zero MD5 reads!
                assertEquals("fake_alpha", ctrl.activeSourceId)
                assertEquals(1, ctrl.entries.size)
                assertEquals("from alpha", ctrl.entries.single().text)
                assertEquals(0, srcB.autoMatchCalls)
                assertEquals(0, fingerprintCalls)
                assertEquals("ThirdPartyShow", signalBus.hints.value["series_title"])

                // 2. Manual selection fetch failure MUST NOT overwrite existing good entries or write 0-danmaku binding
                ctrl.applyManualSelection(srcA, DanmakuItemCandidate(itemId = "BV1_BROKEN", title = "Broken"))
                assertEquals("from alpha", ctrl.entries.single().text)
                assertEquals("BV1xx_cid999", bindingStore.loadEpisode("fake_alpha", fakeSession.media.mediaKey)?.itemId)

                // 3. Domain-level MANUAL_EMPTY blocks ALL sources (even srcA and srcB) on rematch!
                ctrl.applyManualClear()
                assertTrue(ctrl.isManuallyCleared)
                assertTrue(ctrl.entries.isEmpty())
                val prevAlphaCalls = srcA.autoMatchCalls
                ctrl.runFallbackChainLocked(preferredSourceId = null, allowAutoPrompt = false)
                assertTrue(ctrl.isManuallyCleared)
                assertEquals(prevAlphaCalls, srcA.autoMatchCalls)
                assertEquals(0, srcB.autoMatchCalls)

                // 4. Switching source explicitly to srcB clears MANUAL_EMPTY and loads srcB without cache crosstalk
                ctrl.runFallbackChainLocked(preferredSourceId = "fake_beta", allowAutoPrompt = false)
                assertFalse(ctrl.isManuallyCleared)
                assertEquals("fake_beta", ctrl.activeSourceId)
                assertEquals("from beta", ctrl.entries.single().text)
                assertEquals("BV1xx_cid999", bindingStore.loadEpisode("fake_alpha", fakeSession.media.mediaKey)?.itemId)
                assertEquals("beta:42", bindingStore.loadEpisode("fake_beta", fakeSession.media.mediaKey)?.itemId)
            } finally {
                ctrl.release()
            }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `low-confidence danmaku stays silent with zero fetch, zero disk write, zero bus poison, no MANUAL_EMPTY, highlights settings, and allows fallback or rescue`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-ext-dm-lowconf").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val signalBus = DefaultSessionSignalBus()
            val fakeSession = object : ExtensionPlayerSession {
                override val context: Context = fakeContext()
                override val media: MediaPlaybackContext = MediaPlaybackContext(
                    mediaKey = "smb:s1:/Misc/AmbiguousShow_01.mkv",
                    fileName = "AmbiguousShow_01.mkv",
                    urlOrPath = "smb://host/Misc/AmbiguousShow_01.mkv",
                    stableRemoteKey = "smb:s1:/Misc/AmbiguousShow_01.mkv",
                    sourceKind = ExtensionSourceKind.SMB,
                    logicalPath = "Misc/AmbiguousShow_01.mkv",
                )
                override val signalBus: SessionSignalBus = signalBus
                override val positionMs: StateFlow<Long> = MutableStateFlow(0L)
                override val playbackState: StateFlow<PlaybackStatusSnapshot> = MutableStateFlow(PlaybackStatusSnapshot())
                override val seekEvents: Flow<Long> = MutableSharedFlow()
                override val isTvDevice: Boolean = false
                override fun seekTo(targetPositionMs: Long) {}
                override fun showToast(message: String) {}
                override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {}
            }

            var lowConfFetchCalls = 0
            val lowConfSource = object : DanmakuSource {
                override val sourceId: String = "low_conf_src"
                override val displayName: LocalizedText = LocalizedText("LowConf", "低置信源")
                override val defaultPriority: Int = 10
                override val capabilities = DanmakuSourceCapabilities(
                    manualMatchMode = DanmakuManualMatchMode.TWO_STEP_SERIES_EPISODE,
                )

                override suspend fun autoMatch(context: DanmakuMatchContext): DanmakuMatchOutcome =
                    DanmakuMatchOutcome(
                        hit = DanmakuMatchHit(
                            sourceId = sourceId,
                            itemId = "ep1",
                            seriesId = "s1",
                            seriesTitle = "Suspect A",
                            itemTitle = "Ep 1",
                            ambiguous = true,
                            confidence = MatchConfidence.LOW,
                            publishedHints = mapOf("series_title" to "PoisonTitle"),
                        ),
                        suggestedCandidates = listOf(
                            DanmakuSeriesCandidate("s1", "Suspect A", "TV"),
                            DanmakuSeriesCandidate("s2", "Suspect B", "OVA"),
                        ),
                        lowConfidenceSkipped = true,
                    )

                override suspend fun fetchDanmaku(itemId: String): Result<List<DanmakuItem>> {
                    lowConfFetchCalls++
                    return Result.success(listOf(DanmakuItem(1.0, DanmakuMode.SCROLL, 0xFFFFFF, "fetched-$itemId", sourceId)))
                }

                override suspend fun matchFromHints(context: DanmakuMatchContext): DanmakuMatchOutcome {
                    if (context.externalHints["series_title"] == "RescuedShow") {
                        return DanmakuMatchOutcome(
                            hit = DanmakuMatchHit(
                                sourceId = sourceId,
                                itemId = "rescued-ep1",
                                seriesId = "s_rescued",
                                seriesTitle = "RescuedShow",
                                itemTitle = "Ep 1",
                                origin = DanmakuMatchOrigin(MatchOriginKind.HINT_RESCUE),
                                confidence = MatchConfidence.HIGH,
                            ),
                        )
                    }
                    return DanmakuMatchOutcome()
                }
            }

            val fallbackEmptySource = FakeThirdPartyDanmakuSource(
                sourceId = "fallback_empty",
                defaultPriority = 20,
                autoMatchItemId = null,
                itemsById = emptyMap(),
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
            val kvStore = InMemorySourceKeyValueStore()
            val bindingStore = DanmakuBindingStore(kvStore)
            val registry = DanmakuSourceRegistry(
                services,
                services.sharedProxyUrlFlow,
                extraSources = listOf(lowConfSource, fallbackEmptySource),
            )

            val ctrl = DanmakuSessionController(
                session = fakeSession,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )
            try {
                // Low-confidence source must NOT fetch danmaku, NOT persist, NOT publish hints, NOT write MANUAL_EMPTY
                assertEquals(0, lowConfFetchCalls)
                assertTrue(ctrl.entries.isEmpty())
                assertFalse(ctrl.isManuallyCleared)
                assertFalse(bindingStore.isDomainExplicitlyEmpty(fakeSession.media.mediaKey))
                assertEquals(null, bindingStore.loadEpisode("low_conf_src", fakeSession.media.mediaKey))
                assertTrue(signalBus.hints.value.isEmpty())
                // FALLBACK_CHAIN continued to priority-2 source
                assertEquals(1, fallbackEmptySource.autoMatchCalls)
                // Low-confidence status + suggested candidates + highlighted settings button + NO auto modal!
                assertEquals(DanmakuUiMatchStatus.LowConfidence(2), ctrl.matchStatus)
                assertEquals("low_conf_src", ctrl.suggestedCandidates?.sourceId)
                assertEquals(listOf("s1", "s2"), ctrl.suggestedCandidates?.series?.map { it.seriesId })
                assertFalse(ctrl.hasActiveModal.value)
                val settingsAction = ctrl.controlActions.value.first { it.actionId == "danmaku_quick_settings" }
                assertTrue(settingsAction.highlighted)

                // Subsequent high-confidence hint on SignalBus can still rescue because MANUAL_EMPTY was NOT persisted
                signalBus.publish("ext_comment", mapOf("series_title" to "RescuedShow"))
                assertEquals(1, ctrl.entries.size)
                assertEquals("fetched-rescued-ep1", ctrl.entries.single().text)
                assertEquals(null, ctrl.suggestedCandidates)
                val settingsAfterRescue = ctrl.controlActions.value.first { it.actionId == "danmaku_quick_settings" }
                assertFalse(settingsAfterRescue.highlighted)
            } finally {
                ctrl.release()
            }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `persistHistory=false keeps danmaku auto, manual, and clear strictly in-memory with zero disk writes`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-ext-dm-nohist").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val backingKv = InMemorySourceKeyValueStore()
            // Pre-populate a persisted MANUAL_EMPTY sentinel BEFORE incognito session starts to verify read+write isolation
            DanmakuBindingStore(backingKv).saveDomainExplicitEmpty("smb:s1:/Private/SecretShow_01.mkv")
            var writeCount = 0
            val kvStore = object : io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueStore by backingKv {
                override suspend fun putString(key: String, value: String) {
                    writeCount++
                    backingKv.putString(key, value)
                }
                override suspend fun remove(key: String) {
                    writeCount++
                    backingKv.remove(key)
                }
                override suspend fun edit(block: io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueBatch.() -> Unit) {
                    writeCount++
                    backingKv.edit(block)
                }
            }
            val bindingStore = DanmakuBindingStore(kvStore)
            val signalBus = DefaultSessionSignalBus()
            val fakeSession = object : ExtensionPlayerSession {
                override val context: Context = fakeContext()
                override val media: MediaPlaybackContext = MediaPlaybackContext(
                    mediaKey = "smb:s1:/Private/SecretShow_01.mkv",
                    fileName = "SecretShow_01.mkv",
                    urlOrPath = "smb://host/Private/SecretShow_01.mkv",
                    stableRemoteKey = "smb:s1:/Private/SecretShow_01.mkv",
                    sourceKind = ExtensionSourceKind.SMB,
                    logicalPath = "Private/SecretShow_01.mkv",
                    persistHistory = false,
                )
                override val signalBus: SessionSignalBus = signalBus
                override val positionMs: StateFlow<Long> = MutableStateFlow(0L)
                override val playbackState: StateFlow<PlaybackStatusSnapshot> = MutableStateFlow(PlaybackStatusSnapshot())
                override val seekEvents: Flow<Long> = MutableSharedFlow()
                override val isTvDevice: Boolean = false
                override fun seekTo(targetPositionMs: Long) {}
                override fun showToast(message: String) {}
                override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {}
            }
            val src = FakeThirdPartyDanmakuSource(
                sourceId = "fake_priv",
                defaultPriority = 10,
                autoMatchItemId = "ep_1",
                itemsById = mapOf(
                    "ep_1" to listOf(DanmakuItem(1.0, DanmakuMode.SCROLL, 0xFFFFFF, "auto", "fake_priv")),
                    "ep_2" to listOf(DanmakuItem(2.0, DanmakuMode.SCROLL, 0xFFFFFF, "manual", "fake_priv")),
                ),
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
            val registry = DanmakuSourceRegistry(services, services.sharedProxyUrlFlow, extraSources = listOf(src))
            val ctrl = DanmakuSessionController(
                session = fakeSession,
                settingsStore = settingsStore,
                bindingStore = bindingStore,
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )
            try {
                assertEquals(1, ctrl.entries.size)
                assertEquals(0, writeCount, "auto-match must not persist any key when persistHistory=false")
                ctrl.applyManualSelection(src, DanmakuItemCandidate(itemId = "ep_2", seriesId = "s9", seriesTitle = "ManualShow", title = "Ep 2", episodeNumber = "2"))
                assertEquals("manual", ctrl.entries.single().text)
                assertEquals(0, writeCount, "manual selection must not persist any key when persistHistory=false")
                ctrl.applyManualClear()
                assertTrue(ctrl.isManuallyCleared)
                assertEquals(0, writeCount, "manual clear must not persist any key when persistHistory=false")
                ctrl.resetManualClearAndRematch()
                assertFalse(ctrl.isManuallyCleared, "resetManualClearAndRematch must not deadlock on pre-existing disk MANUAL_EMPTY when persistHistory=false")
                assertEquals(1, ctrl.entries.size)
                assertEquals(0, writeCount, "reset rematch must not write disk when persistHistory=false")
            } finally {
                ctrl.release()
            }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `per-source hard timeout unblocks FALLBACK_CHAIN so hanging primary source falls through to healthy secondary source`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-ext-dm-timeout").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val hangingPrimary = object : DanmakuSource {
                override val sourceId: String = "hanging_primary"
                override val displayName = LocalizedText("Hanging Primary", "卡死主源")
                override val defaultPriority: Int = 5
                override val capabilities = DanmakuSourceCapabilities()
                override suspend fun autoMatch(context: DanmakuMatchContext): DanmakuMatchOutcome {
                    kotlinx.coroutines.delay(5_000L)
                    return DanmakuMatchOutcome()
                }
                override suspend fun fetchDanmaku(itemId: String): Result<List<DanmakuItem>> = Result.success(emptyList())
            }
            val healthyFallback = FakeThirdPartyDanmakuSource(
                sourceId = "healthy_fallback",
                defaultPriority = 20,
                autoMatchItemId = "ep_fallback",
                itemsById = mapOf(
                    "ep_fallback" to listOf(DanmakuItem(1.0, DanmakuMode.SCROLL, 0xFFFFFF, "fallback-ok", "healthy_fallback")),
                ),
            )
            val fakeSession = object : ExtensionPlayerSession {
                override val context: Context = fakeContext()
                override val media: MediaPlaybackContext = MediaPlaybackContext(
                    mediaKey = "local:/Anime/HangShow_01.mkv",
                    fileName = "HangShow_01.mkv",
                    urlOrPath = "/Anime/HangShow_01.mkv",
                    sourceKind = ExtensionSourceKind.LOCAL,
                    logicalPath = "Anime/HangShow_01.mkv",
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
            val services = ExtensionHostServices(
                appContext = fakeContext(),
                storage = FakeStorage(),
                secretStorage = FakeSecretStorage(),
                appFilesDir = dir,
                httpClientProvider = DummyHttpProvider,
            )
            val settingsStore = DanmakuExtensionSettingsStore(services.storage, scope)
            settingsStore.ensureLoaded()
            val registry = DanmakuSourceRegistry(
                services,
                services.sharedProxyUrlFlow,
                extraSources = listOf(hangingPrimary, healthyFallback),
            )
            val ctrl = DanmakuSessionController(
                session = fakeSession,
                settingsStore = settingsStore,
                bindingStore = DanmakuBindingStore(InMemorySourceKeyValueStore()),
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Default,
                singleSourceTimeoutMs = 120L,
            )
            try {
                // Wait for async ioDispatcher fallback chain to finish within 2s (far below hangingPrimary's 5s delay)
                val deadline = System.currentTimeMillis() + 2_000L
                while (ctrl.entries.isEmpty() && System.currentTimeMillis() < deadline) {
                    kotlinx.coroutines.delay(20L)
                }
                assertEquals(1, ctrl.entries.size, "Healthy secondary source must load after primary source times out")
                assertEquals("fallback-ok", ctrl.entries.single().text)
                assertEquals("healthy_fallback", ctrl.activeSourceId)
            } finally {
                ctrl.release()
            }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `emits canonical ext-danmaku projection for schema validation`() {
        val outDir = File("build/spec-parity").apply { mkdirs() }
        val defaults = DanmakuExtensionSettings()
        val json = """
        {
          "extensionId": "${DanmakuPlayerExtension.EXTENSION_ID}",
          "schemaVersion": 1,
          "strategy": "FALLBACK_CHAIN",
          "defaults": {
            "featureEnabled": ${defaults.featureEnabled},
            "defaultShow": ${defaults.defaultShow},
            "opacity": ${defaults.opacity},
            "displayArea": ${defaults.displayArea},
            "speedMultiplier": ${defaults.speedMultiplier},
            "mergeDuplicates": ${defaults.mergeDuplicates}
          },
          "builtInSources": ["$LOCAL_DANMAKU_SOURCE_ID"],
          "bindingIsolation": "COMPOSITE_SOURCE_MEDIA_KEY",
          "domainManualEmptySentinel": "$ALL_SOURCES_SENTINEL"
        }
        """.trimIndent()
        File(outDir, "canonical-ext-danmaku-android.json").writeText(json, Charsets.UTF_8)
        assertTrue(File(outDir, "canonical-ext-danmaku-android.json").isFile)
    }

    @Test
    fun `DanmakuBoldMode 3-way AUTO-ON-OFF, JSON blockedKeywords with commas, and session-only visibility toggle preserve global defaultShow`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("uvu-ext-dm-settings").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val storage = FakeStorage()
            val store = DanmakuExtensionSettingsStore(storage, scope)
            store.ensureLoaded()

            // 1. DanmakuBoldMode AUTO follows device (phone=false, TV=true), ON/OFF override, returning to AUTO restores follow-device
            assertEquals(DanmakuBoldMode.AUTO, store.state.value.boldMode)
            assertFalse(store.state.value.toDanmakuConfig(isTv = false).bold)
            assertTrue(store.state.value.toDanmakuConfig(isTv = true).bold)

            store.update { it.copy(boldMode = DanmakuBoldMode.ON) }
            assertTrue(store.state.value.toDanmakuConfig(isTv = false).bold)
            store.update { it.copy(boldMode = DanmakuBoldMode.OFF) }
            assertFalse(store.state.value.toDanmakuConfig(isTv = true).bold)
            store.update { it.copy(boldMode = DanmakuBoldMode.AUTO) }
            assertFalse(store.state.value.toDanmakuConfig(isTv = false).bold)
            assertTrue(store.state.value.toDanmakuConfig(isTv = true).bold)

            // 2. JSON array encoding preserves keywords containing commas without splitting
            val keywordsWithComma = listOf("剧透,慎入", "hello, world", "spoiler")
            store.update { it.copy(blockedKeywords = keywordsWithComma) }
            val reloaded = DanmakuExtensionSettingsStore(storage, scope)
            reloaded.ensureLoaded()
            assertEquals(keywordsWithComma, reloaded.state.value.blockedKeywords)

            // 3. Session-only toggleOverlay & updateConfig(show=...) NEVER overwrite persisted defaultShow
            val hostProxyFlow = MutableStateFlow("http://127.0.0.1:7890")
            val services = ExtensionHostServices(
                appContext = fakeContext(),
                storage = storage,
                secretStorage = FakeSecretStorage(),
                appFilesDir = dir,
                httpClientProvider = DummyHttpProvider,
                sharedProxyUrlFlow = hostProxyFlow,
            )
            val src = FakeThirdPartyDanmakuSource(
                sourceId = "fake_session_toggle",
                defaultPriority = 10,
                autoMatchItemId = "ep1",
                itemsById = mapOf("ep1" to listOf(DanmakuItem(1.0, DanmakuMode.SCROLL, 0xFFFFFF, "hi", "fake_session_toggle"))),
            )
            val registry = DanmakuSourceRegistry(services, services.sharedProxyUrlFlow, extraSources = listOf(src))
            val signalBus = DefaultSessionSignalBus()
            val fakeSession = object : ExtensionPlayerSession {
                override val context: Context = fakeContext()
                override val media: MediaPlaybackContext = MediaPlaybackContext(
                    mediaKey = "local:/Anime/Test_01.mkv",
                    fileName = "Test_01.mkv",
                    urlOrPath = "/Anime/Test_01.mkv",
                    stableRemoteKey = null,
                    sourceKind = ExtensionSourceKind.LOCAL,
                    logicalPath = "Anime/Test_01.mkv",
                )
                override val signalBus: SessionSignalBus = signalBus
                override val positionMs: StateFlow<Long> = MutableStateFlow(0L)
                override val playbackState: StateFlow<PlaybackStatusSnapshot> = MutableStateFlow(PlaybackStatusSnapshot())
                override val seekEvents: Flow<Long> = MutableSharedFlow()
                override val isTvDevice: Boolean = false
                override fun seekTo(targetPositionMs: Long) {}
                override fun showToast(message: String) {}
                override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {}
            }
            val ctrl = DanmakuSessionController(
                session = fakeSession,
                settingsStore = reloaded,
                bindingStore = DanmakuBindingStore(InMemorySourceKeyValueStore()),
                sourceRegistry = registry,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
            )
            try {
                assertTrue(reloaded.state.value.defaultShow)
                assertTrue(ctrl.activeConfig.enabled)

                ctrl.toggleOverlay()
                assertFalse(ctrl.activeConfig.enabled)
                assertTrue(reloaded.state.value.defaultShow, "Session toggleOverlay must NOT overwrite persisted defaultShow")

                ctrl.updateConfig(ctrl.activeConfig.copy(enabled = true, opacity = 0.65f))
                assertTrue(ctrl.activeConfig.enabled)
                assertEquals(0.65f, reloaded.state.value.opacity)
                assertTrue(reloaded.state.value.defaultShow)

                ctrl.updateConfig(ctrl.activeConfig.copy(enabled = false))
                assertFalse(ctrl.activeConfig.enabled)
                assertTrue(reloaded.state.value.defaultShow, "Quick-drawer enabled=false must stay session-only")
            } finally {
                ctrl.release()
            }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
