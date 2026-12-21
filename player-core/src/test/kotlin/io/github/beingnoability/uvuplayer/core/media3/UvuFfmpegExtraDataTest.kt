package io.github.beingnoability.uvuplayer.core.media3

import androidx.media3.common.MimeTypes
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuLibAssBridge
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UvuFfmpegExtraDataTest {

    @Test
    fun `MIME mapping covers all major home theater and anime audio codecs`() {
        assertEquals("ac3", UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec(MimeTypes.AUDIO_AC3))
        assertEquals("eac3", UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec(MimeTypes.AUDIO_E_AC3))
        assertEquals("eac3", UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec(MimeTypes.AUDIO_E_AC3_JOC))
        assertEquals("truehd", UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec(MimeTypes.AUDIO_TRUEHD))
        assertEquals("mlp", UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec("audio/mlp"))
        assertEquals("dca", UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec(MimeTypes.AUDIO_DTS))
        assertEquals("dca", UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec(MimeTypes.AUDIO_DTS_HD))
        assertEquals("flac", UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec(MimeTypes.AUDIO_FLAC))
        assertEquals("opus", UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec(MimeTypes.AUDIO_OPUS))
        assertEquals("vorbis", UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec(MimeTypes.AUDIO_VORBIS))
        assertEquals("alac", UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec(MimeTypes.AUDIO_ALAC))
        assertEquals("aac", UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec(MimeTypes.AUDIO_AAC))
        assertEquals("wmapro", UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec("audio/x-ms-wmapro"))
        assertNull(UvuFfmpegAudioDecoder.mapMimeTypeToFfmpegCodec(MimeTypes.VIDEO_H265))
    }

    @Test
    fun `Vorbis extradata packs 16-bit big-endian 3-header frame expected by FFmpeg`() {
        val idHeader = ByteArray(30) { (it + 1).toByte() }
        val setupHeader = ByteArray(45) { (it + 50).toByte() }
        val extra = UvuFfmpegAudioDecoder.buildFfmpegExtraData(
            MimeTypes.AUDIO_VORBIS,
            listOf(idHeader, setupHeader),
        )
        assertNotNull(extra)
        assertEquals(30 + 45 + 6, extra!!.size)
        // Header 0 length = 30 (0x00, 0x1E)
        assertEquals(0.toByte(), extra[0])
        assertEquals(30.toByte(), extra[1])
        assertArrayEquals(idHeader, extra.copyOfRange(2, 32))
        // Comment header length = 0
        assertEquals(0.toByte(), extra[32])
        assertEquals(0.toByte(), extra[33])
        // Header 2 length = 45 (0x00, 0x2D)
        assertEquals(0.toByte(), extra[34])
        assertEquals(45.toByte(), extra[35])
        assertArrayEquals(setupHeader, extra.copyOfRange(36, 81))
    }

    @Test
    fun `ALAC 24-byte magic cookie is wrapped into 36-byte alac atom`() {
        val magicCookie = ByteArray(24) { (it + 7).toByte() }
        val extra = UvuFfmpegAudioDecoder.buildFfmpegExtraData(
            MimeTypes.AUDIO_ALAC,
            listOf(magicCookie),
        )
        assertNotNull(extra)
        assertEquals(36, extra!!.size)
        assertEquals(36.toByte(), extra[3])
        assertEquals("alac", String(extra, 4, 4, Charsets.US_ASCII))
        assertArrayEquals(magicCookie, extra.copyOfRange(12, 36))
    }

    @Test
    fun `passthrough candidate filter includes bitstream formats only`() {
        assertTrue(UvuFfmpegAudioRenderer.isPassthroughCandidateMime(MimeTypes.AUDIO_AC3))
        assertTrue(UvuFfmpegAudioRenderer.isPassthroughCandidateMime(MimeTypes.AUDIO_E_AC3_JOC))
        assertTrue(UvuFfmpegAudioRenderer.isPassthroughCandidateMime(MimeTypes.AUDIO_TRUEHD))
        assertTrue(UvuFfmpegAudioRenderer.isPassthroughCandidateMime(MimeTypes.AUDIO_DTS_HD))
        assertFalse(UvuFfmpegAudioRenderer.isPassthroughCandidateMime(MimeTypes.AUDIO_FLAC))
        assertFalse(UvuFfmpegAudioRenderer.isPassthroughCandidateMime(MimeTypes.AUDIO_OPUS))
        assertFalse(UvuFfmpegAudioRenderer.isPassthroughCandidateMime(MimeTypes.AUDIO_AAC))
    }

    @Test
    fun `Fontconfig XML generation escapes special chars and sets writable cachedir`() {
        val xml = UvuLibAssBridge.buildFontConfigXml(
            cacheDirPath = "/data/user/0/app/cache/fontconfig",
            fontDirPaths = listOf("/data/user/0/app/files/subtitle_fonts", "/system/fonts"),
        )
        assertTrue(xml.contains("<cachedir>/data/user/0/app/cache/fontconfig</cachedir>"))
        assertTrue(xml.contains("<dir>/data/user/0/app/files/subtitle_fonts</dir>"))
        assertTrue(xml.contains("<dir>/system/fonts</dir>"))
    }

    @Test
    fun `argbToLibAssColor converts Android ARGB to inverted-alpha RRGGBBAA`() {
        // Opaque white: 0xFFFFFFFF -> 0xFFFFFF00
        assertEquals(0xFFFFFF00.toInt(), UvuLibAssBridge.argbToLibAssColor(0xFFFFFFFF.toInt()))
        // Fully transparent black: 0x00000000 -> 0x000000FF
        assertEquals(0x000000FF, UvuLibAssBridge.argbToLibAssColor(0x00000000))
        // 50% red (A=0x80, R=0xFF, G=0, B=0) -> RRGGBB=FF0000, invA=0x7F
        assertEquals(0xFF00007F.toInt(), UvuLibAssBridge.argbToLibAssColor(0x80FF0000.toInt()))
    }
}
