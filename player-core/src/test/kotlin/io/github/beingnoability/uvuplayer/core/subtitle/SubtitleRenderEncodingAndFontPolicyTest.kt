package io.github.beingnoability.uvuplayer.core.subtitle

import io.github.beingnoability.uvuplayer.core.nativebridge.UvuLibAssBridge
import io.github.beingnoability.uvuplayer.core.player.MpvConfigSpec
import io.github.beingnoability.uvuplayer.core.player.MpvEngineActor
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.NativeMpv
import io.github.beingnoability.uvuplayer.core.player.NativeMpvEventSink
import io.github.beingnoability.uvuplayer.core.player.PlayerConfig
import io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig
import io.github.beingnoability.uvuplayer.ui.player.validateSecondarySubtitleFileName
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubtitleRenderEncodingAndFontPolicyTest {

    @Test
    fun `subPos to libass linePosition inverts coordinate system accurately`() {
        assertEquals(0.0, SubtitleEngine.subPosToLibAssLinePosition(100))
        assertEquals(100.0, SubtitleEngine.subPosToLibAssLinePosition(0))
        assertEquals(15.0, SubtitleEngine.subPosToLibAssLinePosition(85))
        assertEquals(0.0, SubtitleEngine.subPosToLibAssLinePosition(150))
        assertEquals(100.0, SubtitleEngine.subPosToLibAssLinePosition(-10))
    }

    @Test
    fun `computeAssPruneDelayMs scales dynamically for large positive subtitle offsets`() {
        assertEquals(60_000L, SubtitleEngine.computeAssPruneDelayMs(0L))
        assertEquals(60_000L, SubtitleEngine.computeAssPruneDelayMs(-30_000L))
        assertEquals(60_000L, SubtitleEngine.computeAssPruneDelayMs(45_000L))
        assertEquals(135_000L, SubtitleEngine.computeAssPruneDelayMs(120_000L))
    }

    @Test
    fun `parseTx3gSample decodes 2-byte length prefixed UTF-8 and UTF-16BE and ignores empty clear packets`() {
        val textBytes = "你好 tx3g\nSecond line".toByteArray(StandardCharsets.UTF_8)
        val packet = ByteArray(2 + textBytes.size + 4)
        packet[0] = ((textBytes.size ushr 8) and 0xFF).toByte()
        packet[1] = (textBytes.size and 0xFF).toByte()
        textBytes.copyInto(packet, destinationOffset = 2)
        assertEquals("你好 tx3g\nSecond line", SubtitleEngine.parseTx3gSample(packet, packet.size))

        // Empty 2-byte clear sample
        assertNull(SubtitleEngine.parseTx3gSample(byteArrayOf(0, 0), 2))

        // UTF-16BE with BOM
        val u16 = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "世界".toByteArray(StandardCharsets.UTF_16BE)
        val u16Pkt = byteArrayOf(0, u16.size.toByte()) + u16
        assertEquals("世界", SubtitleEngine.parseTx3gSample(u16Pkt, u16Pkt.size))
    }

    @Test
    fun `buildAssHeader applies semi-transparent OutlineColour when backgroundBox enabled`() {
        val boxHeader = SrtToAssConverter.buildAssHeader(SubtitleStyleConfig(backgroundBox = true))
        assertTrue(",3,3.5,0.0," in boxHeader, "BorderStyle=3 with outline=3.5 and shadow=0.0 expected: $boxHeader")
        assertTrue(",&H66000000,&H66000000," in boxHeader, "OutlineColour must be semi-transparent black: $boxHeader")

        val plainHeader = SrtToAssConverter.buildAssHeader(SubtitleStyleConfig(backgroundBox = false, borderSize = 2.0f))
        assertTrue(",1,2.8,1.2," in plainHeader, "BorderStyle=1 expected: $plainHeader")
        assertTrue(",&H00000000,&H66000000," in plainHeader, "OutlineColour must be opaque black outline: $plainHeader")
    }

    @Test
    fun `decodeTextBytes distinguishes Korean Russian Japanese Big5 and GB18030 without GB18030 swallowing`() {
        val koreanSrt = "1\n00:00:01,000 --> 00:00:04,000\n안녕하세요 반갑습니다 오늘 날씨가 정말 좋네요\n"
        val koreanBytes = koreanSrt.toByteArray(Charset.forName("EUC-KR"))
        assertEquals(koreanSrt, SrtToAssConverter.decodeTextBytes(koreanBytes))
        assertEquals(koreanSrt, SrtToAssConverter.decodeTextBytes(koreanBytes, languageHint = "ep01.ko.srt"))

        val russianSrt = "1\n00:00:01,000 --> 00:00:04,000\nПривет мир это проверка русских субтитров сегодня отличный день\n"
        val russianBytes = russianSrt.toByteArray(Charset.forName("Windows-1251"))
        assertEquals(russianSrt, SrtToAssConverter.decodeTextBytes(russianBytes))
        assertEquals(russianSrt, SrtToAssConverter.decodeTextBytes(russianBytes, languageHint = "movie.ru.srt"))

        val japaneseSrt = "1\n00:00:01,000 --> 00:00:04,000\nこんにちは、今日はいい天気ですね。アニメの字幕テストです。\n"
        val japaneseBytes = japaneseSrt.toByteArray(Charset.forName("Shift_JIS"))
        assertEquals(japaneseSrt, SrtToAssConverter.decodeTextBytes(japaneseBytes))
        assertEquals(japaneseSrt, SrtToAssConverter.decodeTextBytes(japaneseBytes, languageHint = "ep01.ja.srt"))

        val big5Srt = "1\n00:00:01,000 --> 00:00:04,000\n這是繁體中文字幕測試，我們一起來驗證編碼識別與轉換效果。\n"
        val big5Bytes = big5Srt.toByteArray(Charset.forName("Big5"))
        assertEquals(big5Srt, SrtToAssConverter.decodeTextBytes(big5Bytes, languageHint = "ep01.cht.srt"))
        assertEquals(big5Srt, SrtToAssConverter.decodeTextBytes(big5Bytes))

        val gbSrt = "1\n00:00:01,000 --> 00:00:04,000\n这是简体中文字幕测试，我们一起来验证编码识别与转换效果。\n"
        val gbBytes = gbSrt.toByteArray(Charset.forName("GB18030"))
        assertEquals(gbSrt, SrtToAssConverter.decodeTextBytes(gbBytes))
    }

    @Test
    fun `selectBestFallbackFontPath prefers OEM regular CJK fonts over emoji and mono`() {
        val oemPaths = listOf(
            "/system/fonts/NotoColorEmoji.ttf",
            "/system/fonts/RobotoMono-Regular.ttf",
            "/product/fonts/MiSans-Bold.ttf",
            "/product/fonts/MiSans-Regular.ttf",
        )
        assertEquals("/product/fonts/MiSans-Regular.ttf", UvuLibAssBridge.selectBestFallbackFontPath(oemPaths))

        val android16Paths = listOf(
            "/system/fonts/Roboto-Regular.ttf",
            "/system/fonts/NotoSansSC-Regular.otf",
            "/system/fonts/NotoSansSC-Bold.otf",
        )
        assertEquals("/system/fonts/NotoSansSC-Regular.otf", UvuLibAssBridge.selectBestFallbackFontPath(android16Paths))
    }

    @Test
    fun `validateSecondarySubtitleFileName accepts text formats only`() {
        assertTrue(validateSecondarySubtitleFileName("ep01.en.srt").isSuccess)
        assertTrue(validateSecondarySubtitleFileName("ep01.jp.ass").isSuccess)
        assertTrue(validateSecondarySubtitleFileName("ep01.vtt").isSuccess)
        assertTrue(validateSecondarySubtitleFileName("ep01.ssa").isSuccess)
        assertFalse(validateSecondarySubtitleFileName("ep01.sup").isSuccess)
        assertFalse(validateSecondarySubtitleFileName("ep01.idx").isSuccess)
        assertFalse(validateSecondarySubtitleFileName("ep01.sub").isSuccess)
    }

    @Test
    fun `MpvEngineActor applies sub-pos opaque-box and manages secondary-sid hygiene cleanly`() = runBlocking {
        val fakeMpv = RecordingSubMpv()
        val actor = MpvEngineActor(
            nativeFactory = { fakeMpv },
            isConstrainedMemory = { false },
            logger = null,
        )
        try {
            val cfg = PlayerConfig(
                subtitlePosition = 88,
                subtitleBackgroundBox = true,
                secondarySubtitlePosition = 6,
            )
            val initOpts = MpvConfigSpec.initOptions(cfg, MpvLaunchProfile.COMPAT_SW, false).toMap()
            assertEquals("88", initOpts["sub-pos"])
            assertEquals("opaque-box", initOpts["sub-border-style"])
            assertEquals("#99000000", initOpts["sub-back-color"])
            assertEquals("6", initOpts["secondary-sub-pos"])

            actor.submitInit(cfg, MpvLaunchProfile.COMPAT_SW)
            actor.submitLoad("http://127.0.0.1/ep1.mkv")
            delay(80)
            // loadOnActor resets secondary-sid="no"
            assertEquals("no", fakeMpv.props["secondary-sid"])

            // Attach secondary subtitle #1 -> uses sub-add ... auto + sets secondary-sid
            actor.postAction { setSecondarySubtitleOnActor("/tmp/en.srt", "en") }
            delay(80)
            assertTrue(fakeMpv.commands.any { it.contentEquals(arrayOf("sub-add", "/tmp/en.srt", "auto", "en")) })
            assertEquals("2", fakeMpv.props["secondary-sid"])
            assertEquals("force", fakeMpv.props["secondary-sub-ass-override"])

            // Replace with secondary subtitle #2 -> removes old track #2 first
            actor.postAction { setSecondarySubtitleOnActor("/tmp/jp.srt", "jp") }
            delay(80)
            assertTrue(fakeMpv.commands.any { it.contentEquals(arrayOf("sub-remove", "2")) })
            assertEquals("3", fakeMpv.props["secondary-sid"])

            // Clear secondary subtitle
            actor.postAction { setSecondarySubtitleOnActor(null, null) }
            delay(80)
            assertTrue(fakeMpv.commands.any { it.contentEquals(arrayOf("sub-remove", "3")) })
            assertEquals("no", fakeMpv.props["secondary-sid"])
        } finally {
            actor.releaseAsync().await()
        }
    }

    private class RecordingSubMpv : NativeMpv {
        val props = LinkedHashMap<String, String>()
        val commands = mutableListOf<Array<String>>()
        private var nextSubId = 2
        private val subTrackIds = mutableListOf(1)

        override fun requestLogMessages(minLevel: String): Int = 0
        override fun setOptionString(name: String, value: String) { props[name] = value }
        override fun init() = Unit
        override fun attachBridges(sink: NativeMpvEventSink) = Unit
        override fun deactivateBridges() = Unit
        override fun observeProperty(name: String, format: Int) = Unit
        override fun attachSurface(surface: Any) = Unit
        override fun detachSurface() = Unit
        override fun destroy() = Unit
        override fun command(args: Array<String>) {
            commands += args
            if (args.firstOrNull() == "sub-add") {
                subTrackIds += nextSubId++
            } else if (args.firstOrNull() == "sub-remove") {
                args.getOrNull(1)?.toIntOrNull()?.let { subTrackIds.remove(it) }
            }
        }
        override fun setPropertyString(name: String, value: String) { props[name] = value }
        override fun setPropertyBoolean(name: String, value: Boolean) { props[name] = value.toString() }
        override fun setPropertyInt(name: String, value: Int) { props[name] = value.toString() }
        override fun setPropertyDouble(name: String, value: Double) { props[name] = value.toString() }
        override fun getPropertyString(name: String): String? {
            if (name.startsWith("track-list/") && name.endsWith("/type")) return "sub"
            return props[name]
        }
        override fun getPropertyInt(name: String): Int? {
            if (name == "track-list/count") return subTrackIds.size
            if (name.startsWith("track-list/") && name.endsWith("/id")) {
                val idx = name.removePrefix("track-list/").removeSuffix("/id").toIntOrNull() ?: return null
                return subTrackIds.getOrNull(idx)
            }
            if (name == "sid") return 1
            return props[name]?.toIntOrNull()
        }
        override fun getPropertyDouble(name: String): Double? = props[name]?.toDoubleOrNull()
        override fun getPropertyBoolean(name: String): Boolean? = props[name]?.toBooleanStrictOrNull()
    }
}
