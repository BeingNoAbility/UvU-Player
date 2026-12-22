package io.github.beingnoability.uvuplayer.spec

import io.github.beingnoability.uvuplayer.bangumi.BangumiCandidate
import io.github.beingnoability.uvuplayer.bangumi.BangumiCandidateSource
import io.github.beingnoability.uvuplayer.bangumi.StandaloneBangumiAttributionResolver
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiBbCodeParser
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeRef
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiRichText
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiRichTextNode
import io.github.beingnoability.uvuplayer.danmaku.dandanplaySignature
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuMode
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuSource
import io.github.beingnoability.uvuplayer.danmaku.render.DanmakuPreprocessOptions
import io.github.beingnoability.uvuplayer.danmaku.render.DanmakuPreprocessor
import io.github.beingnoability.uvuplayer.danmaku.render.FixedLaneAllocator
import io.github.beingnoability.uvuplayer.danmaku.render.ScrollLaneAllocator
import io.github.beingnoability.uvuplayer.danmaku.source.BiliXmlSource
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatcher
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayAnime
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayAnimeSummary
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayApi
import io.github.beingnoability.uvuplayer.danmaku.source.DandanplayEpisode
import io.github.beingnoability.uvuplayer.domain.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.domain.MediaIdentityParser
import io.github.beingnoability.uvuplayer.plugin.internal.PluginCrypto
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
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 消费 spec/fixtures/<name>.json 黄金夹具，确保 :plugin-anime-core 与 Go 桌面插件守护进程语义 100% 对等。
 */
class GoldenFixtureParityTest {
    private val fixturesDir: File by lazy {
        listOf(
            File("spec/fixtures"),
            File("../spec/fixtures"),
        ).firstOrNull { it.isDirectory }
            ?: error("无法定位 spec/fixtures 目录: cwd=${File(".").absolutePath}")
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
    fun `episode_extract golden fixture`() {
        val root = loadFixture("episode_extract.json")
        for (elem in root["cases"]!!.jsonArray) {
            val c = elem.jsonObject
            val name = c["name"]!!.jsonPrimitive.content
            val input = c["input"]!!.jsonPrimitive.content
            assertEquals(c.intOrNull("episode"), EpisodeNumberExtractor.extractEpisode(input), "$name episode")
            assertEquals(c.intOrNull("season"), EpisodeNumberExtractor.extractSeason(input), "$name season")
            assertEquals(c.strOrNull("sxxExx"), EpisodeNumberExtractor.formatSxxExx(input), "$name sxxExx")
            assertEquals(c["cleanKeyword"]!!.jsonPrimitive.content, DanmakuMatcher.cleanSearchKeyword(input), "$name cleanKeyword")
            if ("isSpecial" in c) {
                val sp = EpisodeNumberExtractor.extractSpecialInfo(input)
                assertEquals(c["isSpecial"]!!.jsonPrimitive.boolean, sp != null, "$name isSpecial")
                assertEquals(c.intOrNull("specialIndex"), sp?.index, "$name specialIndex")
            }
            if ("episodeDecimal" in c) {
                assertEquals(c.doubleOrNull("episodeDecimal"), EpisodeNumberExtractor.extractFractionalEpisode(input), "$name episodeDecimal")
            }
        }
    }

    @Test
    fun `media_identity_signals golden fixture`() {
        val root = loadFixture("media_identity_signals.json")
        for (elem in root["cases"]!!.jsonArray) {
            val c = elem.jsonObject
            val name = c["name"]!!.jsonPrimitive.content
            val fileName = c["fileName"]!!.jsonPrimitive.content
            val logicalPath = c["logicalPath"]!!.jsonPrimitive.content
            val siblings = c["siblingFileNames"]!!.jsonArray.map { it.jsonPrimitive.content }
            val expected = c["expected"]!!.jsonObject
            val sig = MediaIdentityParser.parse(fileName, logicalPath, siblings)
            assertEquals(expected["categoryHint"]!!.jsonPrimitive.content, sig.categoryHint.name, "$name categoryHint")
            assertEquals(expected["mediaFormHint"]!!.jsonPrimitive.content, sig.mediaFormHint.name, "$name mediaFormHint")
            assertEquals(expected["seriesRoot"]!!.jsonPrimitive.content, sig.seriesRoot, "$name seriesRoot")
            assertEquals(expected.strOrNull("arcSubtitle"), sig.arcSubtitle, "$name arcSubtitle")
            assertEquals(expected.intOrNull("seasonHint"), sig.seasonHint, "$name seasonHint")
            assertEquals(expected["isFinalSeason"]!!.jsonPrimitive.boolean, sig.isFinalSeason, "$name isFinalSeason")
            assertEquals(expected.intOrNull("episodeHint"), sig.episodeHint, "$name episodeHint")
            assertEquals(expected["regularSiblingCount"]!!.jsonPrimitive.int, sig.regularSiblingCount, "$name regularSiblingCount")
            assertEquals(expected.intOrNull("siblingMinEpisode"), sig.siblingMinEpisode, "$name siblingMinEpisode")
            assertEquals(expected.intOrNull("siblingMaxEpisode"), sig.siblingMaxEpisode, "$name siblingMaxEpisode")
            assertEquals(expected["isHeterogeneousFolder"]!!.jsonPrimitive.boolean, sig.isHeterogeneousFolder, "$name isHeterogeneousFolder")
            assertEquals(expected["isGenericFolder"]!!.jsonPrimitive.boolean, sig.isGenericFolder, "$name isGenericFolder")
            assertEquals(expected["firstQuery"]!!.jsonPrimitive.content, sig.queryCandidates.firstOrNull(), "$name firstQuery")
            expected.strOrNull("queryContains")?.let { needle ->
                assertEquals(true, needle in sig.queryCandidates, "$name queryContains=$needle got=${sig.queryCandidates}")
            }
            if ("partHint" in expected) {
                assertEquals(expected.intOrNull("partHint"), sig.partHint, "$name partHint")
            }
            if ("isSpecial" in expected) {
                assertEquals(expected["isSpecial"]!!.jsonPrimitive.boolean, sig.isSpecial, "$name isSpecial")
            }
            if ("specialIndex" in expected) {
                assertEquals(expected.intOrNull("specialIndex"), sig.specialIndex, "$name specialIndex")
            }
            if ("episodeDecimalHint" in expected) {
                assertEquals(expected.doubleOrNull("episodeDecimalHint"), sig.episodeDecimalHint, "$name episodeDecimalHint")
            }
        }
    }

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
            assertEquals(c["expectedMd5Hex"]!!.jsonPrimitive.content, PluginCrypto.md5Hex(text.encodeToByteArray()))
            assertEquals(c["expectedSha256Hex"]!!.jsonPrimitive.content, PluginCrypto.sha256Hex(text))
        }
    }

    @Test
    fun `danmaku_match_rules golden fixture`() {
        val root = loadFixture("danmaku_match_rules.json")
        val matcher = DanmakuMatcher(DandanplayApi(appId = "t", appSecret = "s", baseUrl = "http://127.0.0.1:9"))

        for (elem in root["explicitSeasonCases"]!!.jsonArray) {
            val c = elem.jsonObject
            val title = c["title"]!!.jsonPrimitive.content
            assertEquals(c.intOrNull("expectedSeason"), DanmakuMatcher.extractExplicitSeason(title), title)
        }

        for (elem in root["selectAnimeForSeasonCases"]!!.jsonArray) {
            val c = elem.jsonObject
            val animes = c["animes"]!!.jsonArray.map { item ->
                val obj = item.jsonObject
                DandanplayAnime(animeId = obj["animeId"]!!.jsonPrimitive.long, animeTitle = obj["animeTitle"]!!.jsonPrimitive.content)
            }
            assertEquals(
                c.longOrNull("expectedAnimeId"),
                DanmakuMatcher.selectAnimeForSeason(animes, c.intOrNull("season"))?.animeId,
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
                DanmakuMatcher.selectAnimeForFileNameSearch(animes, effectiveSeason)?.animeId,
                c["name"]!!.jsonPrimitive.content,
            )
        }
    }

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
                ?: DanmakuMatcher.cleanSearchKeyword(fileName)
            val season = c.strOrNull("dandanAnimeTitle")?.let(DanmakuMatcher::extractExplicitSeason)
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
                episodeNumber = c.intOrNull("episodeHint"),
                allowCumulativeSortFallback = allowSortFallback,
                siblingMinEpisode = c.intOrNull("siblingMinEpisode"),
                allowZero = allowZero,
                isSpecial = isSpecial,
                specialIndex = c.intOrNull("specialIndex"),
                episodeDecimalHint = c.doubleOrNull("episodeDecimalHint"),
            )
            assertEquals(c.longOrNull("expectedEpisodeId"), epRef?.id, c["name"]!!.jsonPrimitive.content)
            assertEquals(c["expectedConflict"]!!.jsonPrimitive.boolean, conflict, c["name"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `bili_xml golden fixture`() {
        val root = loadFixture("bili_xml.json")
        for (elem in root["cases"]!!.jsonArray) {
            val c = elem.jsonObject
            val name = c["name"]!!.jsonPrimitive.content
            val parsed = BiliXmlSource.parse(c["xml"]!!.jsonPrimitive.content)
            val expected = c["expected"]!!.jsonArray
            assertEquals(expected.size, parsed.size, "$name size")
            expected.forEachIndexed { idx, expElem ->
                val e = expElem.jsonObject
                val got = parsed[idx]
                assertEquals(e["timeSec"]!!.jsonPrimitive.double, got.timeSec, "$name[$idx] timeSec")
                assertEquals(e["mode"]!!.jsonPrimitive.int, got.mode.code, "$name[$idx] mode")
                assertEquals(e["color"]!!.jsonPrimitive.int, got.color, "$name[$idx] color")
                assertEquals(e["text"]!!.jsonPrimitive.content, got.text, "$name[$idx] text")
            }
        }
    }

    @Test
    fun `bbcode_parse golden fixture`() {
        val root = loadFixture("bbcode_parse.json")
        for (elem in root["parseCases"]!!.jsonArray) {
            val c = elem.jsonObject
            val parsed = BangumiBbCodeParser.parse(
                c["input"]!!.jsonPrimitive.content,
                c["imageBaseUrl"]!!.jsonPrimitive.content,
            )
            assertEquals(c["expectedHasSpoiler"]!!.jsonPrimitive.boolean, parsed.hasSpoiler, c["name"]!!.jsonPrimitive.content)
            (c["expectedEmojis"] as? JsonArray)?.let { expected ->
                val emojis = parsed.nodes.filterIsInstance<BangumiRichTextNode.Emoji>().map { it.code }
                assertEquals(expected.map { it.jsonPrimitive.content }, emojis, c["name"]!!.jsonPrimitive.content)
            }
            (c["expectedLinks"] as? JsonArray)?.let { expected ->
                val links = parsed.nodes.filterIsInstance<BangumiRichTextNode.Link>().map { it.url }
                assertEquals(expected.map { it.jsonPrimitive.content }, links, c["name"]!!.jsonPrimitive.content)
            }
            (c["expectedImageUrls"] as? JsonArray)?.let { expected ->
                val imgs = parsed.nodes.filterIsInstance<BangumiRichTextNode.ImagePlaceholder>().map { it.url }
                assertEquals(expected.map { (it as? JsonPrimitive)?.takeUnless { p -> p is JsonNull }?.content }, imgs)
            }
            (c["expectedPlainContains"] as? JsonArray)?.let { expected ->
                val plain = parsed.collectPlain()
                for (sub in expected) {
                    assertEquals(true, plain.contains(sub.jsonPrimitive.content), "missing ${sub.jsonPrimitive.content} in $plain")
                }
            }
        }
    }

    @Test
    fun `danmaku_layout golden fixture`() {
        val root = loadFixture("danmaku_layout.json")
        for (elem in root["scrollCases"]!!.jsonArray) {
            val c = elem.jsonObject
            val alloc = ScrollLaneAllocator(c["laneCount"]!!.jsonPrimitive.int)
            for (step in c["steps"]!!.jsonArray) {
                val s = step.jsonObject
                when (s["action"]!!.jsonPrimitive.content) {
                    "find" -> assertEquals(
                        s["expectedLane"]!!.jsonPrimitive.int,
                        alloc.findAvailableLane(s["timeSec"]!!.jsonPrimitive.double, s["speed"]!!.jsonPrimitive.double.toFloat()),
                    )
                    "occupy" -> alloc.occupy(
                        s["lane"]!!.jsonPrimitive.int,
                        s["timeSec"]!!.jsonPrimitive.double,
                        s["width"]!!.jsonPrimitive.double.toFloat(),
                    )
                    "allocate" -> assertEquals(
                        s["expectedLane"]!!.jsonPrimitive.int,
                        alloc.allocate(
                            s["timeSec"]!!.jsonPrimitive.double,
                            s["width"]!!.jsonPrimitive.double.toFloat(),
                            s["speed"]!!.jsonPrimitive.double.toFloat(),
                        ),
                    )
                }
            }
        }
        for (elem in root["fixedCases"]!!.jsonArray) {
            val c = elem.jsonObject
            val alloc = FixedLaneAllocator(c["laneCount"]!!.jsonPrimitive.int)
            for (step in c["steps"]!!.jsonArray) {
                val s = step.jsonObject
                when (s["action"]!!.jsonPrimitive.content) {
                    "find" -> assertEquals(
                        s["expectedLane"]!!.jsonPrimitive.int,
                        alloc.findAvailableLane(s["timeSec"]!!.jsonPrimitive.double),
                    )
                    "occupy" -> alloc.occupy(
                        s["lane"]!!.jsonPrimitive.int,
                        s["timeSec"]!!.jsonPrimitive.double,
                        s["durationSec"]!!.jsonPrimitive.double,
                    )
                    "allocate" -> assertEquals(
                        s["expectedLane"]!!.jsonPrimitive.int,
                        alloc.allocate(
                            s["timeSec"]!!.jsonPrimitive.double,
                            s["durationSec"]!!.jsonPrimitive.double,
                        ),
                    )
                }
            }
        }
    }

    @Test
    fun `danmaku_preprocess golden fixture`() {
        val root = loadFixture("danmaku_preprocess.json")
        for (elem in root["cases"]!!.jsonArray) {
            val c = elem.jsonObject
            val name = c["name"]!!.jsonPrimitive.content
            val optsObj = c["options"]!!.jsonObject
            val opts = DanmakuPreprocessOptions(
                hideScroll = optsObj["hideScroll"]!!.jsonPrimitive.boolean,
                hideTop = optsObj["hideTop"]!!.jsonPrimitive.boolean,
                hideBottom = optsObj["hideBottom"]!!.jsonPrimitive.boolean,
                hideColored = optsObj["hideColored"]!!.jsonPrimitive.boolean,
                mergeDuplicates = optsObj["mergeDuplicates"]!!.jsonPrimitive.boolean,
                blockedKeywords = optsObj["blockedKeywords"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            val entries = c["entries"]!!.jsonArray.map { item ->
                val obj = item.jsonObject
                DanmakuEntry(
                    timeSec = obj["timeSec"]!!.jsonPrimitive.double,
                    mode = DanmakuMode.fromCode(obj["mode"]!!.jsonPrimitive.int),
                    color = obj["color"]!!.jsonPrimitive.int,
                    text = obj["text"]!!.jsonPrimitive.content,
                    source = DanmakuSource.DANDANPLAY,
                )
            }
            val got = DanmakuPreprocessor.preprocess(entries, opts)
            val expected = c["expected"]!!.jsonArray
            assertEquals(expected.size, got.size, "$name size got=${got.map { it.text }}")
            expected.forEachIndexed { idx, expElem ->
                val e = expElem.jsonObject
                val g = got[idx]
                assertEquals(e["timeSec"]!!.jsonPrimitive.double, g.timeSec, "$name[$idx] timeSec")
                assertEquals(e["mode"]!!.jsonPrimitive.int, g.mode.code, "$name[$idx] mode")
                assertEquals(e["color"]!!.jsonPrimitive.int, g.color, "$name[$idx] color")
                assertEquals(e["text"]!!.jsonPrimitive.content, g.text, "$name[$idx] text")
            }
        }
    }

    private fun BangumiRichText.collectPlain(): String = buildString {
        fun walk(list: List<BangumiRichTextNode>) {
            list.forEach { n ->
                when (n) {
                    is BangumiRichTextNode.Text -> append(n.value)
                    is BangumiRichTextNode.Styled -> walk(n.children)
                    is BangumiRichTextNode.Link -> walk(n.children)
                    is BangumiRichTextNode.ImagePlaceholder -> append(n.url.orEmpty())
                    is BangumiRichTextNode.Emoji -> append('(').append(n.code).append(')')
                }
            }
        }
        walk(nodes)
    }
}
