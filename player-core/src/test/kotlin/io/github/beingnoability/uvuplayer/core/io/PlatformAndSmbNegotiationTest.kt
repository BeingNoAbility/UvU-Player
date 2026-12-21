package io.github.beingnoability.uvuplayer.core.io

import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.platform.AndroidPlatformInfo
import io.github.beingnoability.uvuplayer.platform.DisplayHdrCapabilities
import io.github.beingnoability.uvuplayer.smb.AndroidSmbClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

class PlatformAndSmbNegotiationTest {

    @Before
    fun resetSigningCache() {
        AndroidSmbClient.clearSigningCacheForTest()
    }

    @Test
    fun `32-bit process is always treated as constrained memory even with 8GB RAM`() {
        assertTrue(
            AndroidPlatformInfo.isConstrainedMemory(
                is64BitProcess = false,
                isLowRamDevice = false,
                totalMemBytes = 8_000_000_000L,
            ),
        )
        assertTrue(
            AndroidPlatformInfo.isConstrainedMemory(
                is64BitProcess = true,
                isLowRamDevice = false,
                totalMemBytes = 2_800_000_000L,
            ),
        )
        assertFalse(
            AndroidPlatformInfo.isConstrainedMemory(
                is64BitProcess = true,
                isLowRamDevice = false,
                totalMemBytes = 6_000_000_000L,
            ),
        )
    }

    @Test
    fun `MStar TV Dolby Vision codec names infer expected profiles`() {
        assertEquals(setOf(5), AndroidPlatformInfo.inferDolbyVisionProfilesFromCodecName("OMX.MS.DOLBY_VISION.DVHE.STN.Decoder"))
        assertEquals(setOf(7), AndroidPlatformInfo.inferDolbyVisionProfilesFromCodecName("OMX.MS.DOLBY_VISION.DVHE.DTR.Decoder"))
        assertEquals(setOf(8), AndroidPlatformInfo.inferDolbyVisionProfilesFromCodecName("OMX.MS.DOLBY_VISION.DVHE.ST.Decoder"))
        assertEquals(setOf(10), AndroidPlatformInfo.inferDolbyVisionProfilesFromCodecName("OMX.MS.DOLBY_VISION.DVAV1.Decoder"))
        val caps = DisplayHdrCapabilities(supportedDvProfiles = setOf(5, 7, 8))
        assertTrue(caps.hasDolbyVisionDecoder)
        assertTrue(caps.canDecodeDv5Hardware)
        assertTrue(caps.canDecodeDv7Hardware)
        assertTrue(caps.canDecodeDv81Hardware)
    }

    @Test
    fun `software codec name filter distinguishes vendor hardware from Google software decoders`() {
        assertTrue(AndroidPlatformInfo.isSoftwareOnlyCodecName("c2.android.hevc.decoder"))
        assertTrue(AndroidPlatformInfo.isSoftwareOnlyCodecName("OMX.google.h264.decoder"))
        assertFalse(AndroidPlatformInfo.isSoftwareOnlyCodecName("OMX.MS.HEVC.Decoder"))
        assertFalse(AndroidPlatformInfo.isSoftwareOnlyCodecName("c2.qti.hevc.decoder"))
    }

    @Test
    fun `optimistic SMB2 signing starts unsigned and caches signing requirement on rejection`() {
        val conn = SmbConnection(
            id = "test-smb",
            name = "NAS",
            host = "192.0.2.10",
            port = 445,
            share = "Media",
            username = "user",
            password = "secret",
            requireEncryption = false,
        )
        assertFalse(AndroidSmbClient.shouldStartWithSigning(conn))
        assertTrue(AndroidSmbClient.isSigningRequiredError(IOException("STATUS_ACCESS_DENIED: Server requires SMB2 signing")))
        assertTrue(AndroidSmbClient.isSigningRequiredError(IllegalStateException("Invalid signature from server")))
        assertFalse(AndroidSmbClient.isSigningRequiredError(IOException("Connection refused")))

        AndroidSmbClient.markConnectionRequiresSigning(conn)
        assertTrue(AndroidSmbClient.shouldStartWithSigning(conn))
    }

    @Test
    fun `encrypted SMB connection always starts with signing enabled`() {
        val encrypted = SmbConnection(
            id = "enc-smb",
            name = "EncNAS",
            host = "192.0.2.11",
            port = 445,
            share = "Secure",
            username = "user",
            password = "secret",
            requireEncryption = true,
        )
        assertTrue(AndroidSmbClient.shouldStartWithSigning(encrypted))
    }
}
