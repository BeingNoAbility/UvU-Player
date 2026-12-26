package io.github.beingnoability.uvuplayer.ext

import io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeMapping
import io.github.beingnoability.uvuplayer.ext.comment.CommentEpisodeRef
import io.github.beingnoability.uvuplayer.ext.comment.mapCommentEpisode
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuBounds
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuConfig
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMode
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuPreprocessOptions
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuPreprocessor
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuTimelineDensity
import io.github.beingnoability.uvuplayer.ext.danmaku.FixedLaneAllocator
import io.github.beingnoability.uvuplayer.ext.danmaku.ScrollLaneAllocator
import io.github.beingnoability.uvuplayer.ext.identity.EpisodeNumberExtractor
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.identity.SafeRegex
import io.github.beingnoability.uvuplayer.ext.identity.buildScopedFolderCacheKey
import io.github.beingnoability.uvuplayer.ext.identity.validateSafeRegexPattern
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.InMemorySourceSecretStore
import io.github.beingnoability.uvuplayer.ext.runtime.MediaWindowReadResult
import io.github.beingnoability.uvuplayer.ext.runtime.MediaWindowStreamer
import io.github.beingnoability.uvuplayer.ext.runtime.SourceCrypto
import io.github.beingnoability.uvuplayer.ext.runtime.computePrefixMd5
import io.github.beingnoability.uvuplayer.ext.settings.FieldVisibilityCondition
import io.github.beingnoability.uvuplayer.ext.settings.LocalizedText
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingField
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingsPersistence
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingsSchema
import io.github.beingnoability.uvuplayer.ext.settings.isVisibleFor
import kotlinx.coroutines.runBlocking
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
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExtSourceSpiGoldenAndContractTest {
    private val fixturesDir: File by lazy {
        listOf(File("spec/fixtures"), File("../spec/fixtures"))
            .firstOrNull { it.isDirectory }
            ?: error("Unable to locate spec/fixtures: cwd=${File(".").absolutePath}")
    }

    private fun loadFixture(name: String): JsonObject =
        Json.parseToJsonElement(File(fixturesDir, name).readText(Charsets.UTF_8)).jsonObject

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.int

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
            assertEquals(c["cleanKeyword"]!!.jsonPrimitive.content, MediaIdentityParser.cleanSearchKeyword(input), "$name cleanKeyword")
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
            if ("queryContains" in expected) {
                val needle = assertNotNull(expected.strOrNull("queryContains"), "$name queryContains must not be null")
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
                DanmakuItem(
                    timeSec = obj["timeSec"]!!.jsonPrimitive.double,
                    mode = DanmakuMode.fromCode(obj["mode"]!!.jsonPrimitive.int),
                    colorRgb = obj["color"]!!.jsonPrimitive.int,
                    text = obj["text"]!!.jsonPrimitive.content,
                    sourceId = "test-source",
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
                assertEquals(e["color"]!!.jsonPrimitive.int, g.colorRgb, "$name[$idx] color")
                assertEquals(e["text"]!!.jsonPrimitive.content, g.text, "$name[$idx] text")
            }
        }
    }

    @Test
    fun `mapCommentEpisode falls back to sort when episodeNumber is null`() {
        val eps = listOf(
            CommentEpisodeRef(id = "e1", isSpecial = false, sort = 1.0, episodeNumber = null, title = "EP 1", commentCount = 3),
            CommentEpisodeRef(id = "e2", isSpecial = false, sort = 2.0, episodeNumber = null, title = "EP 2", commentCount = 5),
            CommentEpisodeRef(id = "sp1", isSpecial = true, sort = 1.0, episodeNumber = null, title = "SP 1", commentCount = 1),
        )
        val mapped = mapCommentEpisode(2L, eps)
        assertTrue(mapped is CommentEpisodeMapping.Mapped)
        assertEquals("e2", mapped.episode.id)
    }

    @Test
    fun `computePrefixMd5 streams chunks without allocating full buffer`() = runBlocking<Unit> {
        val payload = "hello uvu-player streaming fingerprint!".toByteArray(Charsets.UTF_8)
        val streamer = MediaWindowStreamer { offset, maxBytes, onChunk ->
            assertEquals(0L, offset)
            val toRead = minOf(maxBytes.toInt(), payload.size)
            var pos = 0
            while (pos < toRead) {
                val n = minOf(7, toRead - pos)
                onChunk(payload.copyOfRange(pos, pos + n), n)
                pos += n
            }
            MediaWindowReadResult(bytesRead = toRead.toLong(), totalSizeBytes = 1024L)
        }
        val fp = computePrefixMd5(streamer, maxBytes = payload.size.toLong())
        assertNotNull(fp)
        assertEquals(SourceCrypto.md5Hex(payload), fp.value)
        assertEquals(1024L, fp.totalSizeBytes)
    }

    @Test
    fun `SourceSettingsPersistence and SafeRegex enforce schema and bounds`() = runBlocking<Unit> {
        val schema = SourceSettingsSchema(
            fields = listOf(
                SourceSettingField.Toggle("enabled", LocalizedText("Enable", "启用"), defaultValue = true),
                SourceSettingField.Secret("token", LocalizedText("Token", "令牌")),
                SourceSettingField.HttpsEndpoint(
                    key = "endpoint",
                    label = LocalizedText("Endpoint", "地址"),
                    defaultUrl = "https://example.invalid",
                    allowSelfSignedToggleKey = "insecure",
                ),
            ),
        )
        val kv = InMemorySourceKeyValueStore()
        val sec = InMemorySourceSecretStore()
        val initial = SourceSettingsPersistence.load(schema, kv, sec)
        assertEquals("true", initial.values["enabled"])
        assertEquals("https://example.invalid", initial.values["endpoint"])
        assertEquals("false", initial.values["insecure"])
        assertEquals("", initial.secrets["token"])

        SourceSettingsPersistence.save(
            schema, kv, sec,
            values = mapOf("enabled" to "false", "unknownKey" to "ignored"),
            secrets = mapOf("token" to "s3cr3t"),
        )
        val updated = SourceSettingsPersistence.load(schema, kv, sec)
        assertEquals("false", updated.values["enabled"])
        assertNull(kv.getString("unknownKey"))
        assertEquals("s3cr3t", updated.secrets["token"])

        assertNull(validateSafeRegexPattern("(?i)ep(\\d+)"))
        assertNotNull(validateSafeRegexPattern("[unclosed"))
        assertEquals("12", SafeRegex("ep(\\d+)", ignoreCase = true).find("EP12.mkv")?.groupValues?.get(1))
        assertNotNull(buildScopedFolderCacheKey("WEBDAV:c1", "Anime/Show"))
    }

    @Test
    fun `FieldVisibilityCondition and DanmakuBounds enforce conditional visibility and single-source clamping`() {
        val conditionalField = SourceSettingField.Text(
            key = "custom_url",
            label = LocalizedText("Custom URL", "自定义地址"),
            visibleWhen = FieldVisibilityCondition("mode", setOf("CUSTOM")),
        )
        assertTrue(conditionalField.isVisibleFor(mapOf("mode" to "CUSTOM")))
        assertTrue(!conditionalField.isVisibleFor(mapOf("mode" to "BUILTIN")))
        assertTrue(!conditionalField.isVisibleFor(emptyMap()))

        val unconditionalField = SourceSettingField.Toggle(
            key = "enabled",
            label = LocalizedText("Enabled", "启用"),
        )
        assertTrue(unconditionalField.isVisibleFor(emptyMap()))

        val clamped = DanmakuConfig(
            opacity = 9.0f,
            fontSize = 999f,
            displayArea = -1.0f,
            speedMultiplier = 99.0f,
            strokeWidth = 99f,
            maxOnScreen = 9999,
            timeOffsetSec = -9999.0,
        ).clamped()
        assertEquals(DanmakuBounds.OPACITY_MAX, clamped.opacity)
        assertEquals(DanmakuBounds.FONT_SIZE_MAX, clamped.fontSize)
        assertEquals(DanmakuBounds.DISPLAY_AREA_MIN, clamped.displayArea)
        assertEquals(DanmakuBounds.SPEED_MAX, clamped.speedMultiplier)
        assertEquals(DanmakuBounds.STROKE_MAX, clamped.strokeWidth)
        assertEquals(DanmakuBounds.MAX_ON_SCREEN_MAX, clamped.maxOnScreen)
        assertEquals(DanmakuBounds.TIME_OFFSET_MIN, clamped.timeOffsetSec)
    }

    @Test
    fun `danmaku_density golden fixture`() {
        val root = loadFixture("danmaku_density.json")
        for (elem in root["cases"]!!.jsonArray) {
            val c = elem.jsonObject
            val name = c["name"]!!.jsonPrimitive.content
            val durationSec = c["durationSec"]!!.jsonPrimitive.double
            val timeOffsetSec = c["timeOffsetSec"]!!.jsonPrimitive.double
            val bucketCount = c["bucketCount"]!!.jsonPrimitive.int
            val items = c["timestamps"]!!.jsonArray.map {
                DanmakuItem(
                    timeSec = it.jsonPrimitive.double,
                    text = "dm",
                    mode = DanmakuMode.SCROLL,
                    colorRgb = 0xFFFFFF,
                    sourceId = "test",
                )
            }
            val buckets = DanmakuTimelineDensity.computeNormalizedBuckets(
                items = items,
                durationSec = durationSec,
                timeOffsetSec = timeOffsetSec,
                bucketCount = bucketCount,
            )
            if (c["expectEmpty"]!!.jsonPrimitive.boolean) {
                assertTrue(buckets.isEmpty(), "$name expected empty buckets")
            } else {
                assertEquals(c["expectedLength"]!!.jsonPrimitive.int, buckets.size, "$name length")
                assertTrue(buckets.all { it in 0f..1f && it.isFinite() }, "$name bounds")
                val peakIdx = buckets.indices.maxBy { buckets[it] }
                assertEquals(c["expectedPeakBucket"]!!.jsonPrimitive.int, peakIdx, "$name peak")
                val minBucket0 = c.doubleOrNull("minValueAtBucket0")
                val maxBucket0 = c.doubleOrNull("maxValueAtBucket0")
                val maxBucket7 = c.doubleOrNull("maxValueAtBucket7")
                assertTrue(minBucket0 == null || buckets[0] >= minBucket0.toFloat(), "$name bucket[0]=${buckets[0]} < $minBucket0")
                assertTrue(maxBucket0 == null || buckets[0] <= maxBucket0.toFloat(), "$name bucket[0]=${buckets[0]} > $maxBucket0")
                assertTrue(maxBucket7 == null || buckets[7] <= maxBucket7.toFloat(), "$name bucket[7]=${buckets[7]} > $maxBucket7")
            }
        }
    }
}
