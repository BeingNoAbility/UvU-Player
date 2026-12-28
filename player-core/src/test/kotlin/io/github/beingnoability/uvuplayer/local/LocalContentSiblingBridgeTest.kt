package io.github.beingnoability.uvuplayer.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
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

    @Test
    fun `extractCandidatesFromGenericUriPath handles short emulated-0 paths and bounded 1-2 segment prefix stripping`() {
        val fromShortEmulated = LocalContentSiblingBridge.extractCandidatesFromGenericUriPath(
            authority = "org.any.app.provider",
            rawUriPath = "/external/emulated/0/Download/Anime/ep01.mkv",
            displayName = "ep01.mkv",
        )
        assertTrue(
            fromShortEmulated.any {
                it.volumeId == "primary" &&
                    it.relativePath == "Download/Anime/ep01.mkv" &&
                    it.absolutePath == "/storage/emulated/0/Download/Anime/ep01.mkv"
            },
        )

        val fromTwoSegmentAlias = LocalContentSiblingBridge.extractCandidatesFromGenericUriPath(
            authority = "org.any.filemanager.fileprovider",
            rawUriPath = "/provider_root/external_files/Movies/Anime/ep01.mkv",
            displayName = "ep01.mkv",
        )
        assertTrue(fromTwoSegmentAlias.size <= 3)
        assertTrue(fromTwoSegmentAlias.any { it.relativePath == "external_files/Movies/Anime/ep01.mkv" })
        assertTrue(fromTwoSegmentAlias.any { it.relativePath == "Movies/Anime/ep01.mkv" })
        assertFalse(fromTwoSegmentAlias.any { it.relativePath == "Anime/ep01.mkv" })

        val fromRootMapped = LocalContentSiblingBridge.extractCandidatesFromGenericUriPath(
            authority = "org.any.filemanager.fileprovider",
            rawUriPath = "/Movies/ep01.mkv",
            displayName = "ep01.mkv",
        )
        assertTrue(fromRootMapped.size <= 3)
        assertTrue(fromRootMapped.any { it.relativePath == "Movies/ep01.mkv" })

        assertTrue(
            LocalContentSiblingBridge.extractCandidatesFromGenericUriPath(
                authority = "org.any.app.provider",
                rawUriPath = "/emulated/0/Movies/../secret/ep01.mkv",
                displayName = "ep01.mkv",
            ).isEmpty(),
        )
    }

    @Test
    fun `isSafeMediaStoreRelativeDir allows shared media directories and rejects root, private, and traversal paths`() {
        assertTrue(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("Download/Anime/"))
        assertTrue(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("Download/"))
        assertTrue(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("Movies/"))
        assertTrue(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("Movies/Season 1/"))

        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir(null))
        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir(""))
        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("   "))
        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("/"))
        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("///"))
        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("Android/data"))
        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("Android/data/foo"))
        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("android/DATA/com.example/files"))
        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("Android/obb"))
        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("Android/obb/bar"))
        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("Android/media/com.example"))
        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("../secret"))
        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("Movies/../secret"))
        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("Movies%2F..%2Fsecret"))
        assertFalse(LocalContentSiblingBridge.isSafeMediaStoreRelativeDir("Movies\\sub"))
        assertFalse(
            LocalContentSiblingBridge.isSafeMediaStoreRelativeDir(
                rawRelativeDir = "PrivateVault/",
                privateDirPrefixes = listOf("/storage/emulated/0/PrivateVault"),
            ),
        )
        assertFalse(
            LocalContentSiblingBridge.isSafeMediaStoreRelativeDir(
                rawRelativeDir = "Movies/",
                volumeName = "../etc",
            ),
        )
    }

    @Test
    fun `findVerifiedMediaStoreCandidate enforces 5-candidate cap, relative path safety, and 4 KiB byte fingerprint`() {
        val realBytes = ByteArray(8192) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
        val forgedBytes = realBytes.copyOf().apply { this[42] = (this[42].toInt() xor 0xFF).toByte() }
        val callerFingerprint = realBytes.copyOf(LocalContentSiblingBridge.FINGERPRINT_BYTES)

        fun cand(id: Long, rel: String?, bucket: String? = "b1") = LocalContentSiblingBridge.MediaStoreVideoCandidate(
            rowId = id,
            contentUri = "content://media/external/video/media/$id",
            displayName = "ep01.mkv",
            size = realBytes.size.toLong(),
            volumeName = "external_primary",
            relativePath = rel,
            bucketId = bucket,
        )

        // 1. Cap strictly stops at 5 candidates even when candidate #6 has matching bytes
        val sevenCandidates = (1L..7L).map { id -> cand(id, "Movies/Show/") }
        val openedForCap = mutableListOf<Long>()
        val cappedResult = LocalContentSiblingBridge.findVerifiedMediaStoreCandidate(
            candidates = sevenCandidates.asSequence(),
            expectedName = "ep01.mkv",
            expectedSize = realBytes.size.toLong(),
            callerFingerprint = callerFingerprint,
        ) { candidate ->
            openedForCap += candidate.rowId
            ByteArrayInputStream(if (candidate.rowId == 6L) realBytes else forgedBytes)
        }
        assertNull(cappedResult)
        assertEquals(LocalContentSiblingBridge.MAX_MEDIASTORE_FINGERPRINT_CANDIDATES, openedForCap.size)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), openedForCap)

        // 2. Unsafe Android/data and root candidates are skipped before opening streams; safe Download/Anime matches
        val mixedCandidates = listOf(
            cand(10L, "Android/data/foo/"),
            cand(11L, "/"),
            cand(12L, "Download/Anime/"),
        )
        val openedForMixed = mutableListOf<Long>()
        val matched = LocalContentSiblingBridge.findVerifiedMediaStoreCandidate(
            candidates = mixedCandidates.asSequence(),
            expectedName = "ep01.mkv",
            expectedSize = realBytes.size.toLong(),
            callerFingerprint = callerFingerprint,
        ) { candidate ->
            openedForMixed += candidate.rowId
            ByteArrayInputStream(realBytes)
        }
        assertNotNull(matched)
        assertEquals(12L, requireNotNull(matched).rowId)
        assertEquals(listOf(12L), openedForMixed)

        // 3. Candidate with null relativePath is unconditionally rejected before opening any stream
        val nullRelCand = cand(20L, null, bucket = "bucket_42")
        val openedForNullRel = mutableListOf<Long>()
        val nullRelResult = LocalContentSiblingBridge.findVerifiedMediaStoreCandidate(
            candidates = sequenceOf(nullRelCand),
            expectedName = "ep01.mkv",
            expectedSize = realBytes.size.toLong(),
            callerFingerprint = callerFingerprint,
        ) { candidate ->
            openedForNullRel += candidate.rowId
            ByteArrayInputStream(realBytes)
        }
        assertNull(nullRelResult)
        assertTrue(openedForNullRel.isEmpty())
    }

    @Test
    fun `deriveRelativeDirFromLegacyPath validates storage paths and rejects root, private, and Android data dirs`() {
        assertEquals(
            "external_primary" to "Movies/",
            LocalContentSiblingBridge.deriveRelativeDirFromLegacyPath("/storage/emulated/0/Movies/ep01.mkv"),
        )
        assertEquals(
            "external_primary" to "Download/Anime/",
            LocalContentSiblingBridge.deriveRelativeDirFromLegacyPath("/storage/emulated/0/Download/Anime/ep01.mkv"),
        )
        assertEquals(
            "ABCD-1234" to "Anime/",
            LocalContentSiblingBridge.deriveRelativeDirFromLegacyPath("/storage/ABCD-1234/Anime/ep01.mkv"),
        )
        assertEquals(
            null to null,
            LocalContentSiblingBridge.deriveRelativeDirFromLegacyPath("/storage/emulated/0/ep01.mkv"),
        )
        assertEquals(
            null to null,
            LocalContentSiblingBridge.deriveRelativeDirFromLegacyPath("/storage/ABCD-1234/ep01.mkv"),
        )
        assertEquals(
            null to null,
            LocalContentSiblingBridge.deriveRelativeDirFromLegacyPath("/data/user/0/com.example/files/ep01.mkv"),
        )
        assertEquals(
            null to null,
            LocalContentSiblingBridge.deriveRelativeDirFromLegacyPath("/storage/emulated/0/Movies/../secret/ep01.mkv"),
        )
        val (vol, androidDataDir) = LocalContentSiblingBridge.deriveRelativeDirFromLegacyPath(
            "/storage/emulated/0/Android/data/com.example/files/ep01.mkv",
        )
        assertFalse(
            LocalContentSiblingBridge.isSafeMediaStoreRelativeDir(
                rawRelativeDir = androidDataDir,
                volumeName = vol,
            ),
        )
    }
}
