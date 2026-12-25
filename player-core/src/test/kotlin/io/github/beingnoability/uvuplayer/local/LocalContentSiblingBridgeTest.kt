package io.github.beingnoability.uvuplayer.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LocalContentSiblingBridgeTest {

    @Test
    fun `verifyDirectFileThreeFactor enforces path security, displayName, size, and 4 KiB byte fingerprint`() {
        val rootDir = Files.createTempDirectory("uvu_bridge_test").toFile()
        try {
            val mediaDir = File(rootDir, "movies").apply { mkdirs() }
            val privateDir = File(rootDir, "private_app").apply { mkdirs() }
            val pkg = "io.github.beingnoability.uvuplayer"
            val privatePrefixes = listOf(privateDir.canonicalPath)

            val realBytes = ByteArray(8192) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
            val videoFile = File(mediaDir, "ep01.mkv").apply { writeBytes(realBytes) }
            val validFingerprint = realBytes.copyOf(LocalContentSiblingBridge.FINGERPRINT_BYTES)

            // 1. Genuine match passes all 3 factors
            val verified = LocalContentSiblingBridge.verifyDirectFileThreeFactor(
                rawPath = videoFile.path,
                packageName = pkg,
                privateDirPrefixes = privatePrefixes,
                expectedName = "ep01.mkv",
                expectedSize = realBytes.size.toLong(),
                callerFingerprint = validFingerprint,
            )
            assertNotNull(verified)
            assertEquals(videoFile.canonicalPath, verified?.canonicalPath)

            // 2. Confused-deputy defense: forged same size + same name, but different first 4 KiB bytes -> REJECTED!
            val forgedFingerprint = validFingerprint.copyOf().apply { this[100] = (this[100].toInt() xor 0xFF).toByte() }
            assertNull(
                LocalContentSiblingBridge.verifyDirectFileThreeFactor(
                    rawPath = videoFile.path,
                    packageName = pkg,
                    privateDirPrefixes = privatePrefixes,
                    expectedName = "ep01.mkv",
                    expectedSize = realBytes.size.toLong(),
                    callerFingerprint = forgedFingerprint,
                ),
            )

            // 3. Wrong size -> REJECTED
            assertNull(
                LocalContentSiblingBridge.verifyDirectFileThreeFactor(
                    rawPath = videoFile.path,
                    packageName = pkg,
                    privateDirPrefixes = privatePrefixes,
                    expectedName = "ep01.mkv",
                    expectedSize = realBytes.size.toLong() + 1L,
                    callerFingerprint = validFingerprint,
                ),
            )

            // 4. Wrong display name -> REJECTED
            assertNull(
                LocalContentSiblingBridge.verifyDirectFileThreeFactor(
                    rawPath = videoFile.path,
                    packageName = pkg,
                    privateDirPrefixes = privatePrefixes,
                    expectedName = "other.mkv",
                    expectedSize = realBytes.size.toLong(),
                    callerFingerprint = validFingerprint,
                ),
            )

            // 5. Private directory or symlink escape -> REJECTED even with matching fingerprint
            val secretVideo = File(privateDir, "secret.mkv").apply { writeBytes(realBytes) }
            val symlinkEscape = File(mediaDir, "link.mkv")
            Files.createSymbolicLink(symlinkEscape.toPath(), secretVideo.toPath())

            assertNull(
                LocalContentSiblingBridge.verifyDirectFileThreeFactor(
                    rawPath = secretVideo.path,
                    packageName = pkg,
                    privateDirPrefixes = privatePrefixes,
                    expectedName = "secret.mkv",
                    expectedSize = realBytes.size.toLong(),
                    callerFingerprint = validFingerprint,
                ),
            )
            assertNull(
                LocalContentSiblingBridge.verifyDirectFileThreeFactor(
                    rawPath = symlinkEscape.path,
                    packageName = pkg,
                    privateDirPrefixes = privatePrefixes,
                    expectedName = "link.mkv",
                    expectedSize = realBytes.size.toLong(),
                    callerFingerprint = validFingerprint,
                ),
            )
        } finally {
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun `matchCandidateInsideSafTree enforces volume equality and strict directory boundary`() {
        val cand = LocalContentSiblingBridge.CandidateVolumePath(
            volumeId = "primary",
            relativePath = "Movies/Anime/ep01.mkv",
            absolutePath = "/storage/emulated/0/Movies/Anime/ep01.mkv",
        )
        assertEquals(
            "primary:Movies/Anime/ep01.mkv" to "primary:Movies/Anime",
            LocalContentSiblingBridge.matchCandidateInsideSafTree("primary:Movies", cand),
        )
        assertEquals(
            "primary:Movies/Anime/ep01.mkv" to "primary:Movies/Anime",
            LocalContentSiblingBridge.matchCandidateInsideSafTree("primary:", cand),
        )
        // Prefix spoofing: tree "primary:Mov" MUST NOT match "Movies/Anime/ep01.mkv"
        assertNull(LocalContentSiblingBridge.matchCandidateInsideSafTree("primary:Mov", cand))
        // Different volume MUST NOT match
        assertNull(LocalContentSiblingBridge.matchCandidateInsideSafTree("1234-5678:Movies", cand))
        // Path traversal rejected
        val badCand = cand.copy(relativePath = "Movies/../Secret/ep01.mkv")
        assertNull(LocalContentSiblingBridge.matchCandidateInsideSafTree("primary:Movies", badCand))
    }

    @Test
    fun `extractCandidatesFromGenericUriPath handles AOSP documents, storage roots, generic FileProvider and blocks traversal`() {
        val fromDoc = LocalContentSiblingBridge.extractCandidatesFromGenericUriPath(
            authority = "com.android.externalstorage.documents",
            rawUriPath = "/document/primary%3AMovies%2FShow%2Fep01.mkv",
            displayName = "ep01.mkv",
        )
        assertTrue(fromDoc.any { it.volumeId == "primary" && it.relativePath == "Movies/Show/ep01.mkv" })

        val fromSd = LocalContentSiblingBridge.extractCandidatesFromGenericUriPath(
            authority = "com.android.externalstorage.documents",
            rawUriPath = "/document/ABCD-1234%3AAnime%2Fep01.mkv",
            displayName = "ep01.mkv",
        )
        assertTrue(fromSd.any { it.volumeId == "ABCD-1234" && it.relativePath == "Anime/ep01.mkv" })

        val fromGenericProvider = LocalContentSiblingBridge.extractCandidatesFromGenericUriPath(
            authority = "org.any.filemanager.fileprovider",
            rawUriPath = "/external_files/Movies/ep01.mkv",
            displayName = "ep01.mkv",
        )
        assertTrue(fromGenericProvider.any { it.volumeId == "primary" && it.relativePath == "Movies/ep01.mkv" })

        val fromEmulated = LocalContentSiblingBridge.extractCandidatesFromGenericUriPath(
            authority = "org.any.app.provider",
            rawUriPath = "/root/storage/emulated/0/Download/ep01.mkv",
            displayName = "ep01.mkv",
        )
        assertTrue(fromEmulated.any { it.volumeId == "primary" && it.relativePath == "Download/ep01.mkv" })

        // Traversal blocked
        assertTrue(
            LocalContentSiblingBridge.extractCandidatesFromGenericUriPath(
                authority = "org.any.app.provider",
                rawUriPath = "/external_files/Movies/../../etc/ep01.mkv",
                displayName = "ep01.mkv",
            ).isEmpty(),
        )
        assertTrue(
            LocalContentSiblingBridge.extractCandidatesFromGenericUriPath(
                authority = "org.any.app.provider",
                rawUriPath = "/external_files/Movies%2F..%2Fsecret/ep01.mkv",
                displayName = "ep01.mkv",
            ).isEmpty(),
        )
    }
}
