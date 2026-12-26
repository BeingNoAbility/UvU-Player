package io.github.beingnoability.uvuplayer.source.bangumi

import io.github.beingnoability.uvuplayer.ext.comment.CommentImageUrlDecision
import io.github.beingnoability.uvuplayer.ext.comment.CommentRichText
import io.github.beingnoability.uvuplayer.ext.comment.CommentRichTextNode
import io.github.beingnoability.uvuplayer.ext.comment.CommentSourceFactory
import io.github.beingnoability.uvuplayer.ext.identity.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceSecretStore
import io.github.beingnoability.uvuplayer.ext.runtime.SourceRuntimeContext
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingField
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BangumiGoldenAndSourceTest {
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
    fun `bangumi_attribution golden fixture`() {
        val root = loadFixture("bangumi_attribution.json")
        for (elem in root["standaloneAttributionCases"]!!.jsonArray) {
            val c = elem.jsonObject
            val fileName = c["fileName"]!!.jsonPrimitive.content
            val logicalPath = c.strOrNull("logicalPath").orEmpty()
            val siblings = (c["siblingFileNames"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
            val signals = if (logicalPath.isNotEmpty() || siblings.isNotEmpty()) {
                MediaIdentityParser.parse(fileName, logicalPath, siblings)
            } else null
            val allowedTypes = (c["allowedTypes"] as? JsonArray)?.map { it.jsonPrimitive.int }
                ?: signals?.categoryHint?.primaryBangumiTypes()
                ?: listOf(2)
            val query = c.strOrNull("dandanAnimeTitle")
                ?: signals?.queryCandidates?.firstOrNull()
                ?: MediaIdentityParser.cleanSearchKeyword(fileName)
            val season = c.strOrNull("dandanAnimeTitle")?.let(MediaIdentityParser::extractExplicitSeason)
                ?: signals?.seasonHint
                ?: EpisodeNumberExtractor.extractSeason(fileName)
            val ep = c.intOrNull("episodeHint")
            val candidates = c["bangumiSearchResults"]!!.jsonArray.mapNotNull { item ->
                val obj = item.jsonObject
                val type = obj.intOrNull("type")
                if (type != null && type !in allowedTypes) null else BangumiCandidate(
                    subjectId = obj["subjectId"]!!.jsonPrimitive.long,
                    title = obj["title"]!!.jsonPrimitive.content,
                    type = type,
                    date = obj.strOrNull("date"),
                    episodeCount = obj.intOrNull("episodeCount"),
                    platform = obj.strOrNull("platform"),
                    ratingTotal = obj.intOrNull("ratingTotal"),
                    sources = setOf(BangumiCandidateSource.TITLE_SEARCH),
                )
            }
            val sel = StandaloneBangumiAttributionResolver.disambiguateCandidates(
                candidates = candidates,
                queryTitle = query,
                targetSeason = season,
                episodeNumber = ep,
                signals = signals,
                allowedTypes = allowedTypes,
            )
            assertEquals(c.longOrNull("expectedSubjectId"), sel.chosen?.subjectId, c["name"]!!.jsonPrimitive.content)
            assertEquals(c["expectedConflict"]!!.jsonPrimitive.boolean, sel.conflict, c["name"]!!.jsonPrimitive.content)
        }
        for (elem in root["resolveEpisodeCases"]!!.jsonArray) {
            val c = elem.jsonObject
            val episodes = c["episodes"]!!.jsonArray.map { item ->
                val obj = item.jsonObject
                val title = obj.strOrNull("nameCn")?.takeIf { it.isNotBlank() } ?: obj.strOrNull("name").orEmpty()
                BangumiEpisodeRef(
                    id = obj["id"]!!.jsonPrimitive.long,
                    type = obj["type"]!!.jsonPrimitive.int,
                    sort = obj["sort"]!!.jsonPrimitive.double,
                    episodeNumber = obj.doubleOrNull("ep"),
                    title = title,
                    commentCount = 0,
                )
            }
            val allowSortFallback = (c["allowCumulativeSortFallback"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.boolean ?: false
            val allowZero = (c["allowZero"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.boolean ?: false
            val isSpecial = (c["isSpecial"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.boolean ?: false
            val (epRef, conflict) = StandaloneBangumiAttributionResolver.resolveEpisodeFromList(
                episodes = episodes,
                spec = BangumiEpisodeLocateSpec(
                    episodeNumber = c.intOrNull("episodeHint"),
                    allowCumulativeSortFallback = allowSortFallback,
                    siblingMinEpisode = c.intOrNull("siblingMinEpisode"),
                    allowZero = allowZero,
                    isSpecial = isSpecial,
                    specialIndex = c.intOrNull("specialIndex"),
                    episodeDecimalHint = c.doubleOrNull("episodeDecimalHint"),
                ),
            )
            assertEquals(c.longOrNull("expectedEpisodeId"), epRef?.id, c["name"]!!.jsonPrimitive.content)
            assertEquals(c["expectedConflict"]!!.jsonPrimitive.boolean, conflict, c["name"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `bbcode_parse golden fixture and direct emoji imageUrl resolution`() {
        val root = loadFixture("bbcode_parse.json")
        for (elem in root["parseCases"]!!.jsonArray) {
            val c = elem.jsonObject
            val base = c["imageBaseUrl"]!!.jsonPrimitive.content
            val parsed = BangumiBbCodeParser.parse(c["input"]!!.jsonPrimitive.content, base)
            assertEquals(c["expectedHasSpoiler"]!!.jsonPrimitive.boolean, parsed.hasSpoiler, c["name"]!!.jsonPrimitive.content)
            if ("expectedEmojis" in c) {
                val expected = c["expectedEmojis"]!!.jsonArray
                val emojiNodes = parsed.nodes.filterIsInstance<CommentRichTextNode.Emoji>()
                assertEquals(expected.map { it.jsonPrimitive.content }, emojiNodes.map { it.code }, c["name"]!!.jsonPrimitive.content)
                emojiNodes.forEach { emoji ->
                    if (bangumiEmojiImagePath(emoji.code) != null) {
                        assertTrue(emoji.imageUrl?.startsWith(base.trimEnd('/')) == true, "Emoji ${emoji.code} must carry resolved imageUrl")
                    } else {
                        assertNull(emoji.imageUrl, "Text emoji ${emoji.code} must not carry imageUrl")
                    }
                }
            }
            if ("expectedLinks" in c) {
                val expected = c["expectedLinks"]!!.jsonArray
                val links = parsed.nodes.filterIsInstance<CommentRichTextNode.Link>().map { it.url }
                assertEquals(expected.map { it.jsonPrimitive.content }, links, c["name"]!!.jsonPrimitive.content)
            }
            if ("expectedImageUrls" in c) {
                val expected = c["expectedImageUrls"]!!.jsonArray
                val imgs = parsed.nodes.filterIsInstance<CommentRichTextNode.ImagePlaceholder>().map { it.url }
                assertEquals(expected.map { (it as? JsonPrimitive)?.takeUnless { p -> p is JsonNull }?.content }, imgs)
            }
            if ("expectedPlainContains" in c) {
                val expected = c["expectedPlainContains"]!!.jsonArray
                val plain = parsed.collectPlain()
                for (sub in expected) {
                    assertTrue(plain.contains(sub.jsonPrimitive.content), "missing ${sub.jsonPrimitive.content} in $plain")
                }
            }
        }
    }

    @Test
    fun `ServiceLoader discovers BangumiCommentSourceFactory and enforces cfdanban media policy, Bearer scoping, TLS isolation, and secret retention across proxy changes`() = runBlocking<Unit> {
        val factories = ServiceLoader.load(CommentSourceFactory::class.java).toList()
        val factory = factories.firstOrNull { it.sourceId == BANGUMI_SOURCE_ID }
        assertNotNull(factory)
        val http = HttpClient(OkHttp)
        val proxyFlow = MutableStateFlow("")
        val recordedInsecureCalls = mutableListOf<Set<String>>()
        try {
            val runtime = object : SourceRuntimeContext {
                override val sourceId: String = BANGUMI_SOURCE_ID
                override val kvStore = InMemorySourceKeyValueStore()
                override val secretStore = InMemorySourceSecretStore()
                override val cacheDir: File = File(System.getProperty("java.io.tmpdir"))
                override val sharedProxyUrlFlow: StateFlow<String> = proxyFlow
                override fun httpClient(insecureOriginUrls: Set<String>, followRedirects: Boolean, proxyOverride: String?): HttpClient {
                    recordedInsecureCalls += insecureOriginUrls
                    return http
                }
            }
            val discovered = factory.create(runtime)
            assertEquals(CommentImageUrlDecision.AUTO_LOAD, discovered.mediaPolicyFlow.value.evaluateImageUrl("https://lain.bgm.tv/pic/photo/l/test.jpg"))
            assertFalse("Authorization" in discovered.mediaPolicyFlow.value.requestHeaders("https://lain.bgm.tv/pic/photo/l/test.jpg"))
            assertFalse("X-API-Key" in discovered.mediaPolicyFlow.value.requestHeaders("https://lain.bgm.tv/pic/photo/l/test.jpg"))
            discovered.close()

            // Open-source unconfigured build hides GATEWAY and defaults to OFFICIAL
            val openSource = BangumiCommentSource(runtime, BangumiBuiltinGatewaySpec("", ""))
            val openPresets = (openSource.settingsSchema.fields.first() as SourceSettingField.SingleChoice).options.map { it.value }
            assertFalse("GATEWAY" in openPresets)
            assertTrue("CUSTOM_GATEWAY" in openPresets)

            // CUSTOM_GATEWAY with allowSelfSigned=true & proxyImages=false MUST NEVER put lain.bgm.tv in insecureOrigins
            recordedInsecureCalls.clear()
            openSource.onSettingsChanged(
                values = mapOf(
                    "preset" to "CUSTOM_GATEWAY",
                    "custom_gateway_url" to "https://api.example.com/bgm/v0/",
                    "custom_gateway_allow_self_signed_tls" to "true",
                    "custom_gateway_proxy_images" to "false",
                ),
                secrets = mapOf("custom_gateway_api_key" to "gw_secret_token"),
            )
            assertTrue(recordedInsecureCalls.last().none { it.contains("lain.bgm.tv") })
            assertTrue(openSource.mediaPolicyFlow.value.insecureImageOrigins().isEmpty())
            assertFalse("Authorization" in openSource.mediaPolicyFlow.value.requestHeaders("https://api.example.com/bgm/lain/img/smiles/tv/01.gif"))

            // Enabling gateway image proxy scopes Bearer ONLY to exact (scheme, host, port) + path prefix
            openSource.onSettingsChanged(
                values = mapOf(
                    "preset" to "CUSTOM_GATEWAY",
                    "custom_gateway_url" to "https://api.example.com/bgm",
                    "custom_gateway_allow_self_signed_tls" to "true",
                    "custom_gateway_proxy_images" to "true",
                ),
                secrets = mapOf("custom_gateway_api_key" to "gw_secret_token"),
            )
            val proxiedPolicy = openSource.mediaPolicyFlow.value
            assertEquals(CommentImageUrlDecision.AUTO_LOAD, proxiedPolicy.evaluateImageUrl("https://lain.bgm.tv/img/smiles/tv/01.gif"))
            assertEquals(CommentImageUrlDecision.AUTO_LOAD, proxiedPolicy.evaluateImageUrl("https://api.example.com/bgm/lain/img/smiles/tv/01.gif"))
            assertEquals("Bearer gw_secret_token", proxiedPolicy.requestHeaders("https://api.example.com/bgm/lain/img/smiles/tv/01.gif")["Authorization"])
            assertFalse("Authorization" in proxiedPolicy.requestHeaders("https://api.example.com/bgm/lain-evil/pic.jpg"))
            assertFalse("Authorization" in proxiedPolicy.requestHeaders("https://api.example.com/other/pic.jpg"))
            assertFalse("Authorization" in proxiedPolicy.requestHeaders("https://lain.bgm.tv/img/smiles/tv/01.gif"))
            // Path traversal, encoded dots/slashes, backslashes, userinfo, and fragments must NEVER receive Bearer token
            val traversalUrls = listOf(
                "https://api.example.com/bgm/lain/../../other-app/probe.png",
                "https://api.example.com/bgm/lain/./img.png",
                "https://api.example.com/bgm/lain/%2e%2e/other-app/probe.png",
                "https://api.example.com/bgm/lain/%2E%2E/other-app/probe.png",
                "https://api.example.com/bgm/lain/img%2f..%2fother.png",
                "https://api.example.com/bgm/lain\\..\\other.png",
                "https://api.example.com/bgm/lain/%5cother.png",
                "https://user:pass@api.example.com/bgm/lain/img/smiles/tv/01.gif",
                "https://api.example.com/bgm/lain/img/smiles/tv/01.gif#frag",
            )
            for (badUrl in traversalUrls) {
                assertFalse("Authorization" in proxiedPolicy.requestHeaders(badUrl), "Must block Bearer for $badUrl")
            }
            assertEquals(setOf("https://api.example.com/bgm/lain"), proxiedPolicy.insecureImageOrigins())

            // Changing sharedProxyUrlFlow preserves lastConfigSecrets (Bearer key NOT wiped across rebuildStack!)
            proxyFlow.value = "http://127.0.0.1:7890"
            var waited = 0
            while (openSource.mediaPolicyFlow.value.proxyOverride() != "http://127.0.0.1:7890" && waited < 100) {
                delay(20)
                waited++
            }
            val afterProxyPolicy = openSource.mediaPolicyFlow.value
            assertEquals("http://127.0.0.1:7890", afterProxyPolicy.proxyOverride())
            assertEquals("Bearer gw_secret_token", afterProxyPolicy.requestHeaders("https://api.example.com/bgm/lain/img/smiles/tv/01.gif")["Authorization"])

            // Validation checks: missing key rejected; custom image URL ignored when proxyImages=false, validated when true
            val missingKeyErrs = openSource.validateSettings(
                mapOf("preset" to "CUSTOM_GATEWAY", "custom_gateway_url" to "https://api.example.com/bgm"),
                emptyMap(),
            )
            assertTrue(missingKeyErrs.any { it.fieldKey == "custom_gateway_api_key" })
            val disabledImgErrs = openSource.validateSettings(
                mapOf(
                    "preset" to "CUSTOM_GATEWAY",
                    "custom_gateway_url" to "https://api.example.com/bgm",
                    "custom_gateway_proxy_images" to "false",
                    "custom_gateway_image_url" to "http://bad.remote.invalid",
                ),
                mapOf("custom_gateway_api_key" to "valid_key"),
            )
            assertTrue(disabledImgErrs.isEmpty(), "Stale image URL must not block save when proxyImages=false: $disabledImgErrs")
            val enabledBadImgErrs = openSource.validateSettings(
                mapOf(
                    "preset" to "CUSTOM_GATEWAY",
                    "custom_gateway_url" to "https://api.example.com/bgm",
                    "custom_gateway_proxy_images" to "true",
                    "custom_gateway_image_url" to "http://bad.remote.invalid",
                ),
                mapOf("custom_gateway_api_key" to "valid_key"),
            )
            assertTrue(enabledBadImgErrs.any { it.fieldKey == "custom_gateway_image_url" })
            openSource.close()

            // Configured built-in gateway exposes GATEWAY option and normalizes URLs cleanly
            val builtinSource = BangumiCommentSource(runtime, BangumiBuiltinGatewaySpec("https://api.example.com/bgm/p1/", "builtin_key"))
            val builtinPresets = (builtinSource.settingsSchema.fields.first() as SourceSettingField.SingleChoice).options.map { it.value }
            assertTrue("GATEWAY" in builtinPresets)
            assertEquals("https://api.example.com/bgm", normalizeBangumiGatewayBaseUrl("https://api.example.com/bgm/v0/"))
            assertEquals("https://bgm.example.com", normalizeBangumiGatewayBaseUrl("https://bgm.example.com/"))
            assertEquals("https://api.example.com/bgm/lain", deriveDefaultGatewayImageBaseUrl("https://api.example.com/bgm"))
            assertEquals("https://bgm.example.com/bgm/lain", deriveDefaultGatewayImageBaseUrl("https://bgm.example.com"))
            builtinSource.close()
        } finally {
            http.close()
        }
    }

    @Test
    fun `noise video queries and uncorroborated single zero-overlap candidates are marked low confidence while English anime succeeds`() {
        assertTrue(StandaloneBangumiAttributionResolver.isNoiseVideoQuery("VID_20260101"))
        assertTrue(StandaloneBangumiAttributionResolver.isNoiseVideoQuery("IMG_001"))
        assertTrue(StandaloneBangumiAttributionResolver.isNoiseVideoQuery("DSC_0099"))
        assertTrue(StandaloneBangumiAttributionResolver.isNoiseVideoQuery("ScreenRecording"))
        assertTrue(StandaloneBangumiAttributionResolver.isNoiseVideoQuery("test"))
        assertTrue(!StandaloneBangumiAttributionResolver.isNoiseVideoQuery("Violet Evergarden"))
        assertTrue(!StandaloneBangumiAttributionResolver.isNoiseVideoQuery("Frieren"))

        val noiseSelection = StandaloneBangumiAttributionResolver.disambiguateCandidates(
            candidates = listOf(
                BangumiCandidate(subjectId = 1001L, title = "某随机条目", type = 2, sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
            ),
            queryTitle = "VID_20260101",
            targetSeason = null,
            episodeNumber = null,
            signals = null,
            allowedTypes = listOf(2),
        )
        assertTrue(noiseSelection.conflict)
        assertEquals(1001L, noiseSelection.chosen?.subjectId)

        val uncorroboratedAscii = StandaloneBangumiAttributionResolver.disambiguateCandidates(
            candidates = listOf(
                BangumiCandidate(subjectId = 1002L, title = "无关中文条目", type = 2, sources = setOf(BangumiCandidateSource.TITLE_SEARCH)),
            ),
            queryTitle = "RandomClip",
            targetSeason = null,
            episodeNumber = null,
            signals = null,
            allowedTypes = listOf(2),
        )
        assertTrue(uncorroboratedAscii.conflict)

        val corroboratedEnglishAnime = StandaloneBangumiAttributionResolver.disambiguateCandidates(
            candidates = listOf(
                BangumiCandidate(
                    subjectId = 400602L,
                    title = "葬送的芙莉莲",
                    originalTitle = "葬送のフリーレン",
                    type = 2,
                    date = "2023-09-29",
                    episodeCount = 28,
                    platform = "TV",
                    ratingTotal = 18000,
                    sources = setOf(BangumiCandidateSource.TITLE_SEARCH),
                ),
            ),
            queryTitle = "Frieren",
            targetSeason = 1,
            episodeNumber = 1,
            signals = MediaIdentityParser.parse("[Subs] Frieren - 01 [1080p].mkv"),
            allowedTypes = listOf(2),
        )
        assertEquals(400602L, corroboratedEnglishAnime.chosen?.subjectId)
        assertTrue(!corroboratedEnglishAnime.conflict)
    }

    private fun CommentRichText.collectPlain(): String = buildString {
        fun walk(list: List<CommentRichTextNode>) {
            list.forEach { n ->
                when (n) {
                    is CommentRichTextNode.Text -> append(n.value)
                    is CommentRichTextNode.Styled -> walk(n.children)
                    is CommentRichTextNode.Link -> walk(n.children)
                    is CommentRichTextNode.ImagePlaceholder -> append(n.url.orEmpty())
                    is CommentRichTextNode.Emoji -> append('(').append(n.code).append(')')
                }
            }
        }
        walk(nodes)
    }
}
