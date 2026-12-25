package io.github.beingnoability.uvuplayer

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.jdtech.mpv.MPVLib
import io.github.beingnoability.uvuplayer.backup.BackupSettingsV1
import io.github.beingnoability.uvuplayer.backup.BackupWebDavConnectionV1
import io.github.beingnoability.uvuplayer.backup.UvuBackupCodec
import io.github.beingnoability.uvuplayer.backup.UvuBackupPayloadV1
import io.github.beingnoability.uvuplayer.core.media3.Media3PlayerEngine
import io.github.beingnoability.uvuplayer.core.nativebridge.AssFrameGeometry
import io.github.beingnoability.uvuplayer.core.nativebridge.AssStyleOverrideSpec
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuDoviBridge
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuFfmpegAudioBridge
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuLibAssBridge
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuNativeLoader
import io.github.beingnoability.uvuplayer.core.platform.AppLanguage
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.MpvPlayerEngine
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlayerConfig
import io.github.beingnoability.uvuplayer.core.player.SwitchablePlaybackEngine
import io.github.beingnoability.uvuplayer.core.security.AndroidCredentialCipher
import io.github.beingnoability.uvuplayer.core.security.CredentialProtectionException
import io.github.beingnoability.uvuplayer.platform.AndroidPlatformInfo
import io.github.beingnoability.uvuplayer.playback.PinnedFolderRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.UvuDatabaseProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoreInstrumentationSmokeTest {

    private val appContext
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @Test
    fun ffmpegAudioBridgeLoadsAndOpensDecoders() {
        assertTrue("UvuFfmpegAudioBridge should load on ARM device", UvuFfmpegAudioBridge.isAvailable())
        assertTrue("AC-3 should be supported", UvuFfmpegAudioBridge.supportsCodec("ac3"))
        assertTrue("DTS (dca) should be supported", UvuFfmpegAudioBridge.supportsCodec("dca"))
        assertTrue("FLAC should be supported", UvuFfmpegAudioBridge.supportsCodec("flac"))
        val handle = UvuFfmpegAudioBridge.createDecoder(
            codecName = "ac3",
            extraData = null,
            outputFloat = false,
            rawSampleRate = 48_000,
            rawChannelCount = 2,
        )
        assertTrue("FFmpeg AC-3 decoder handle must be non-zero", handle != 0L)
        UvuFfmpegAudioBridge.flushDecoder(handle)
        UvuFfmpegAudioBridge.releaseDecoder(handle)
    }

    @Test
    fun libAssBridgeDualRendererBorderStyleAndSubPosSmoke() {
        assertTrue("UvuLibAssBridge should load on ARM device", UvuLibAssBridge.isAvailable())
        val fontCfg = UvuLibAssBridge.ensureFontConfigFile(appContext)
        assertTrue("fonts.conf must exist", fontCfg.isFile)
        val fallbackFont = UvuLibAssBridge.findDefaultFallbackFontPath()
        assertNotNull("Fallback CJK/system font must be discovered", fallbackFont)

        val handle = UvuLibAssBridge.create(
            fontsDir = null,
            fontConfigPath = fontCfg.absolutePath,
            defaultFontPath = fallbackFont,
            defaultFontFamily = null,
            glyphCacheMax = 512,
            bitmapCacheMb = 8,
        )
        assertTrue("libass handle must be non-zero", handle != 0L)
        try {
            UvuLibAssBridge.setFrameGeometry(
                handle = handle,
                geometry = AssFrameGeometry(
                    frameW = 640,
                    frameH = 360,
                    storageW = 640,
                    storageH = 360,
                    marginT = 0,
                    marginB = 0,
                    marginL = 0,
                    marginR = 0,
                    useMargins = false,
                    par = 1.0,
                ),
            )
            // Primary style with BorderStyle=3 + translucent dark box + sub-pos=90 (linePosition=10.0)
            UvuLibAssBridge.setStyleOverride(
                handle = handle,
                style = AssStyleOverrideSpec(
                    mode = UvuLibAssBridge.OVERRIDE_MODE_FORCE,
                    fontScale = 1.0,
                    fontName = null,
                    fontSize = 28.0,
                    primaryColorAssRgba = 0xFFFFFF00.toInt(),
                    outlineColorAssRgba = 0x00000099,
                    backColorAssRgba = 0x00000000,
                    bold = false,
                    outline = 3.5,
                    shadow = 0.0,
                    borderStyle = 3,
                    marginV = 12,
                    linePosition = 10.0,
                ),
            )
            // Secondary style near top (sub-pos=10 -> linePosition=90.0)
            UvuLibAssBridge.setSecondaryStyleOverride(
                handle = handle,
                style = AssStyleOverrideSpec(
                    mode = UvuLibAssBridge.OVERRIDE_MODE_FORCE,
                    fontScale = 0.85,
                    fontName = null,
                    fontSize = 24.0,
                    primaryColorAssRgba = 0xFFFFFF00.toInt(),
                    outlineColorAssRgba = 0x00000000,
                    backColorAssRgba = 0x00000080,
                    bold = false,
                    outline = 2.0,
                    shadow = 0.0,
                    borderStyle = 1,
                    marginV = 12,
                    linePosition = 90.0,
                ),
            )

            val primaryAss = """
                [Script Info]
                ScriptType: v4.00+
                PlayResX: 640
                PlayResY: 360
                [V4+ Styles]
                Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
                Style: Default,Sans,28,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,2,0,2,10,10,10,1
                [Events]
                Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,Primary Subtitle Line
            """.trimIndent().toByteArray(Charsets.UTF_8)

            val secondaryAss = """
                [Script Info]
                ScriptType: v4.00+
                PlayResX: 640
                PlayResY: 360
                [V4+ Styles]
                Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
                Style: Default,Sans,24,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,2,0,8,10,10,10,1
                [Events]
                Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,Secondary Subtitle Line
            """.trimIndent().toByteArray(Charsets.UTF_8)

            assertTrue(UvuLibAssBridge.openMemoryTrack(handle, primaryAss))
            assertTrue(UvuLibAssBridge.openSecondaryMemoryTrack(handle, secondaryAss))

            val bitmap = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
            try {
                val dirty = IntArray(4)
                val r1 = UvuLibAssBridge.renderToBitmap(handle, 1_000L, bitmap, 1.0f, dirty, renderPrimary = true)
                assertEquals(UvuLibAssBridge.RENDER_RENDERED, r1)
                assertTrue("Dirty rect width must be > 0", dirty[2] > dirty[0])
                assertTrue("Dirty rect height must be > 0", dirty[3] > dirty[1])

                val r2 = UvuLibAssBridge.renderToBitmap(handle, 1_000L, bitmap, 1.0f, dirty, renderPrimary = true)
                assertEquals(UvuLibAssBridge.RENDER_UNCHANGED, r2)

                // Secondary-only render (primary PGS/VobSub overlay mode) must also succeed cleanly
                val r3 = UvuLibAssBridge.renderToBitmap(handle, 1_500L, bitmap, 1.0f, dirty, renderPrimary = false)
                assertTrue(r3 == UvuLibAssBridge.RENDER_RENDERED || r3 == UvuLibAssBridge.RENDER_UNCHANGED)
            } finally {
                bitmap.recycle()
            }

            UvuLibAssBridge.clearSecondaryTrack(handle)
            UvuLibAssBridge.clearTrack(handle)
        } finally {
            UvuLibAssBridge.destroy(handle)
        }
    }

    @Test
    fun doviBridgeLoadsAndHandlesInvalidInputSafely() {
        assertTrue("UvuDoviBridge should load libdovi.so", UvuDoviBridge.isAvailable())
        assertNull(UvuDoviBridge.convertDv7RpuTo81(byteArrayOf(0x00, 0x01, 0x02, 0x03)))
    }

    @Test
    fun mpvLibCreateInitDestroyWithCr017LogSilence() {
        UvuNativeLoader.ensureMpvLoaded()
        val mpv = requireNotNull(MPVLib.create(appContext)) { "MPVLib.create returned null" }
        try {
            mpv.requestLogMessages("no")
            mpv.setOptionString("vo", "null")
            mpv.setOptionString("ao", "null")
            mpv.init()
        } finally {
            mpv.destroy()
        }
    }

    @Test
    fun switchablePlaybackEngineSurfaceRotationAndKernelSwitch() = runBlocking {
        val engine = SwitchablePlaybackEngine(
            createMedia3 = { Media3PlayerEngine(appContext) },
            createMpv = { MpvPlayerEngine(appContext, AndroidPlatformInfo(appContext)) },
        )
        val st1 = SurfaceTexture(101).apply { setDefaultBufferSize(640, 360) }
        val s1 = Surface(st1)
        val st2 = SurfaceTexture(102).apply { setDefaultBufferSize(360, 640) }
        val s2 = Surface(st2)
        try {
            val config = PlayerConfig(enableLogs = false)
            engine.ensureEngine(PlaybackEngineKind.MEDIA3, config)
            assertEquals(PlaybackEngineKind.MEDIA3, engine.activeEngineKind.value)
            assertEquals(0L, engine.engineGeneration.value)

            engine.attachSurface(s1)
            engine.updateSurfaceSize(640, 360)
            // Simulate orientation rotation surface replacement
            engine.detachSurface()
            engine.attachSurface(s2)
            engine.updateSurfaceSize(360, 640)

            // Switch from Media3 to MPV compat kernel -> generation bumps cleanly
            engine.ensureEngine(PlaybackEngineKind.MPV, config, MpvLaunchProfile.COMPAT_SW)
            assertEquals(PlaybackEngineKind.MPV, engine.activeEngineKind.value)
            assertEquals(1L, engine.engineGeneration.value)
            engine.detachSurface()
        } finally {
            engine.releaseAndAwait()
            s1.release()
            st1.release()
            s2.release()
            st2.release()
        }
    }

    @Test
    fun androidKeystoreCipherAndBackupArchiveRoundTrip() {
        val cipher = AndroidCredentialCipher()
        val protectedVal = cipher.protect("smoke:test", "super-secret-value-42")
        assertNotEquals("super-secret-value-42", protectedVal)
        assertEquals("super-secret-value-42", cipher.unprotect("smoke:test", protectedVal))

        var aadFailed = false
        try {
            cipher.unprotect("smoke:wrong-purpose", protectedVal)
        } catch (_: CredentialProtectionException) {
            aadFailed = true
        }
        assertTrue("Keystore GCM AAD mismatch must reject decryption", aadFailed)

        val payload = UvuBackupPayloadV1(
            includeSecrets = true,
            settings = BackupSettingsV1(appLanguage = AppLanguage.EN.tag, subtitlePosition = 92),
            webDavConnections = listOf(
                BackupWebDavConnectionV1(
                    id = "smoke-dav",
                    name = "Smoke",
                    baseUrl = "https://example.invalid/dav",
                    username = "u",
                    password = "p",
                ),
            ),
        )
        val archive = UvuBackupCodec.encrypt(payload, "smoke-pass".toCharArray(), iterations = 10_000)
        val decoded = UvuBackupCodec.decrypt(archive, "smoke-pass".toCharArray())
        assertEquals(92, decoded.settings.subtitlePosition)
        assertEquals("p", decoded.webDavConnections.single().password)
    }

    @Test
    fun cleanV1DatabaseInitializesAndRoundTripsRecordsAndPins() = runBlocking {
        val dbFile = UvuDatabaseProvider.databaseFile(appContext)
        assertTrue("Clean v1 DB filename must be uvu_v1.db", dbFile.name == "uvu_v1.db")

        val recRepo = PlaybackRecordRepositoryImpl.get(appContext)
        val pinRepo = PinnedFolderRepositoryImpl.get(appContext)
        val testKey = "smoke:androidTest:${System.nanoTime()}"
        val testPinPath = "/smoke/${System.nanoTime()}"
        try {
            recRepo.upsert(
                PlaybackRecord(
                    id = 0L,
                    media_key = testKey,
                    source_kind = "EXTERNAL",
                    url = "https://example.invalid/smoke.mkv",
                    content_uri = null,
                    title = "smoke.mkv",
                    position_ms = 42_000L,
                    duration_ms = 120_000L,
                    watch_progress = 0.35,
                    is_completed = 0L,
                    last_played_at = System.currentTimeMillis(),
                ),
            )
            val loaded = recRepo.getByMediaKey(testKey)
            assertNotNull(loaded)
            assertEquals(42_000L, loaded?.position_ms)

            pinRepo.pin("EXTERNAL", "smoke-src", testPinPath, "Smoke Pin")
            assertTrue(pinRepo.isPinned("EXTERNAL", "smoke-src", testPinPath))
        } finally {
            recRepo.deleteByKey(testKey)
            pinRepo.unpin("EXTERNAL", "smoke-src", testPinPath)
            assertFalse(pinRepo.isPinned("EXTERNAL", "smoke-src", testPinPath))
        }
    }
}
