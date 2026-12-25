package io.github.beingnoability.uvuplayer.source.dandanplay

import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceFactory
import io.github.beingnoability.uvuplayer.ext.identity.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceSecretStore
import io.github.beingnoability.uvuplayer.ext.runtime.SourceCrypto
import io.github.beingnoability.uvuplayer.ext.runtime.SourceRuntimeContext
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DandanplayGoldenAndSourceTest {
    private val fixturesDir: File by lazy {
        listOf(File("spec/fixtures"), File("../spec/fixtures"))
            .firstOrNull { it.isDirectory }
            ?: error("Unable to locate spec/fixtures")
    }

    private fun loadFixture(name: String): JsonObject =
        Json.parseToJsonElement(File(fixturesDir, name).readText(Charsets.UTF_8)).jsonObject

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.int

    private fun JsonObject.longOrNull(key: String): Long? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.long

    private fun JsonObject.strOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

    private fun JsonObject.doubleOrNull(key: String): Double? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.double

    @Test
    fun `dandanplay_signature golden fixture`() {
        val root = loadFixture("dandanplay_signature.json")
        for (elem in root["signatureCases"]!!.jsonArray) {
            val c = elem.jsonObject
            val sig = dandanplaySignature(
                appId = c["appId"]!!.jsonPrimitive.content,
                timestamp = c["timestamp"]!!.jsonPrimitive.long,
                path = c["path"]!!.jsonPrimitive.content,
                appSecret = c["appSecret"]!!.jsonPrimitive.content,
            )
            assertEquals(c["expectedSignature"]!!.jsonPrimitive.content, sig, c["name"]!!.jsonPrimitive.content)
        }
        for (elem in root["hashVectors"]!!.jsonArray) {
            val c = elem.jsonObject
            val text = c["utf8Text"]!!.jsonPrimitive.content
            assertEquals(c["expectedMd5Hex"]!!.jsonPrimitive.content, SourceCrypto.md5Hex(text.encodeToByteArray()))
            assertEquals(c["expectedSha256Hex"]!!.jsonPrimitive.content, SourceCrypto.sha256Hex(text))
        }
    }

    @Test
    fun `danmaku_match_rules golden fixture`() {
        val root = loadFixture("danmaku_match_rules.json")
        val client = HttpClient(OkHttp)
        try {
            val matcher = DandanplayMatcher(DandanplayApi(httpClient = client, appId = "t", appSecret = "s", baseUrl = "http://127.0.0.1:9"))

            for (elem in root["explicitSeasonCases"]!!.jsonArray) {
                val c = elem.jsonObject
                val title = c["title"]!!.jsonPrimitive.content
                assertEquals(c.intOrNull("expectedSeason"), DandanplayMatcher.extractExplicitSeason(title), title)
            }

            for (elem in root["selectAnimeForSeasonCases"]!!.jsonArray) {
                val c = elem.jsonObject
                val animes = c["animes"]!!.jsonArray.map { item ->
                    val obj = item.jsonObject
                    DandanplayAnime(animeId = obj["animeId"]!!.jsonPrimitive.long, animeTitle = obj["animeTitle"]!!.jsonPrimitive.content)
                }
                assertEquals(
                    c.longOrNull("expectedAnimeId"),
                    DandanplayMatcher.selectAnimeForSeason(animes, c.intOrNull("season"))?.animeId,
                    c["name"]!!.jsonPrimitive.content,
                )
            }

            for (elem in root["locateEpisodeCases"]!!.jsonArray) {
                val c = elem.jsonObject
                val episodes = c["episodes"]!!.jsonArray.map { item ->
                    val obj = item.jsonObject
                    DandanplayEpisode(
                        episodeId = obj["episodeId"]!!.jsonPrimitive.long,
                        episodeNumber = obj.strOrNull("episodeNumber"),
                        episodeTitle = obj["episodeTitle"]!!.jsonPrimitive.content,
                    )
                }
                val found = matcher.locateEpisode(
                    episodes = episodes,
                    locate = EpisodeLocateContext(
                        fileName = c["fileName"]!!.jsonPrimitive.content,
                        episodeHint = c.intOrNull("episodeHint"),
                        episodeOrdinalHint = c.intOrNull("episodeOrdinalHint"),
                        bangumiEpisodeOffset = c["bangumiEpisodeOffset"]!!.jsonPrimitive.long,
                        allowReverseOffset = c["allowReverseOffset"]!!.jsonPrimitive.boolean,
                        allowFileNameFallback = c["allowFileNameFallback"]!!.jsonPrimitive.boolean,
                        siblingMinEpisode = c.intOrNull("siblingMinEpisode"),
                        isSpecial = (c["isSpecial"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.boolean ?: false,
                        specialIndex = c.intOrNull("specialIndex"),
                        episodeDecimalHint = c.doubleOrNull("episodeDecimalHint"),
                    ),
                )
                assertEquals(c.longOrNull("expectedEpisodeId"), found?.episodeId, c["name"]!!.jsonPrimitive.content)
            }

            for (elem in root["selectAnimeForFileNameSearchCases"]!!.jsonArray) {
                val c = elem.jsonObject
                val animes = c["animes"]!!.jsonArray.map { item ->
                    val obj = item.jsonObject
                    DandanplayAnimeSummary(
                        animeId = obj["animeId"]!!.jsonPrimitive.long,
                        animeTitle = obj["animeTitle"]!!.jsonPrimitive.content,
                    )
                }
                val effectiveSeason = c.intOrNull("seasonHint")
                    ?: EpisodeNumberExtractor.extractSeason(c["fileName"]!!.jsonPrimitive.content)
                assertEquals(
                    c.longOrNull("expectedAnimeId"),
                    DandanplayMatcher.selectAnimeForFileNameSearchDetailed(animes, effectiveSeason)?.anime?.animeId,
                    c["name"]!!.jsonPrimitive.content,
                )
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `ServiceLoader discovers DandanplayDanmakuSourceFactory and validates custom server settings`() {
        val factories = ServiceLoader.load(DanmakuSourceFactory::class.java).toList()
        val factory = factories.firstOrNull { it.sourceId == DANDANPLAY_SOURCE_ID }
        assertNotNull(factory)
        val http = HttpClient(OkHttp)
        try {
            val source = factory.create(
                object : SourceRuntimeContext {
                    override val sourceId: String = DANDANPLAY_SOURCE_ID
                    override val kvStore = InMemorySourceKeyValueStore()
                    override val secretStore = InMemorySourceSecretStore()
                    override val cacheDir: File = File(System.getProperty("java.io.tmpdir"))
                    override fun httpClient(insecureOriginUrls: Set<String>, followRedirects: Boolean, proxyOverride: String?): HttpClient = http
                },
            )
            assertTrue(source.isConfigured)
            assertTrue(source.capabilities.usesFingerprint)
            val errors = source.validateSettings(
                mapOf("gateway_mode" to "CUSTOM_SERVER", "custom_base_url" to "http://remote.example.com"),
                emptyMap(),
            )
            assertTrue(errors.any { it.fieldKey == "custom_base_url" })
        } finally {
            http.close()
        }
    }

    @Test
    fun `low-confidence noise queries and low-relevance candidates mark ambiguous and preserve suggestions`() {
        assertTrue(DandanplayMatcher.isNoiseFileNameQuery("VID_20260101"))
        assertTrue(DandanplayMatcher.isNoiseFileNameQuery("IMG_001"))
        assertTrue(DandanplayMatcher.isNoiseFileNameQuery("ScreenRecording_1234"))
        assertTrue(DandanplayMatcher.isNoiseFileNameQuery("demo"))
        assertTrue(DandanplayMatcher.isNoiseFileNameQuery("20260101"))
        assertTrue(!DandanplayMatcher.isNoiseFileNameQuery("Frieren"))
        assertTrue(!DandanplayMatcher.isNoiseFileNameQuery("Violet Evergarden"))
        assertTrue(!DandanplayMatcher.isNoiseFileNameQuery("葬送的芙莉莲"))

        val singleNoise = DandanplayMatcher.selectAnimeForFileNameSearchDetailed(
            animes = listOf(DandanplayAnimeSummary(animeId = 101L, animeTitle = "某番剧")),
            seasonHint = null,
            queryTitle = "VID_20260101",
        )
        assertNotNull(singleNoise)
        assertTrue(singleNoise.ambiguous)
        assertEquals(listOf(101L), singleNoise.candidateAnimes.map { it.animeId })

        val singleUnrelatedCjk = DandanplayMatcher.selectAnimeForFileNameSearchDetailed(
            animes = listOf(DandanplayAnimeSummary(animeId = 202L, animeTitle = "完全无关的作品名")),
            seasonHint = null,
            queryTitle = "家庭旅游录像",
        )
        assertNotNull(singleUnrelatedCjk)
        assertTrue(singleUnrelatedCjk.ambiguous)
        assertEquals(listOf(202L), singleUnrelatedCjk.candidateAnimes.map { it.animeId })

        val closeTwo = DandanplayMatcher.selectAnimeForFileNameSearchDetailed(
            animes = listOf(
                DandanplayAnimeSummary(animeId = 301L, animeTitle = "星空物语 甲篇"),
                DandanplayAnimeSummary(animeId = 302L, animeTitle = "星空物语 乙篇"),
            ),
            seasonHint = null,
            queryTitle = "星空物语",
        )
        assertNotNull(closeTwo)
        assertTrue(closeTwo.ambiguous)
        assertEquals(2, closeTwo.candidateAnimes.size)
    }
}
