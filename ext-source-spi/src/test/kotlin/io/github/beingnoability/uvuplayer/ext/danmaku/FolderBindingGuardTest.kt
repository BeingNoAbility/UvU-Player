package io.github.beingnoability.uvuplayer.ext.danmaku

import io.github.beingnoability.uvuplayer.ext.identity.MediaCategoryHint
import io.github.beingnoability.uvuplayer.ext.identity.MediaFormHint
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.identity.buildScopedFolderCacheKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FolderBindingGuardTest {

    private fun signals(
        fileName: String = "Frieren.S01E02.mkv",
        logicalPath: String = "Anime/Frieren/Season 1/Frieren.S01E02.mkv",
        categoryHint: MediaCategoryHint = MediaCategoryHint.ANIME,
        mediaFormHint: MediaFormHint = MediaFormHint.TV,
        seriesRoot: String = "Frieren",
        seasonHint: Int? = 1,
        episodeHint: Int? = 2,
        isHeterogeneousFolder: Boolean = false,
        normalizedParentDir: String = "Anime/Frieren/Season 1",
        isGenericFolder: Boolean = false,
        isSpecial: Boolean = false,
    ): MediaIdentitySignals = MediaIdentitySignals(
        fileName = fileName,
        logicalPath = logicalPath,
        categoryHint = categoryHint,
        mediaFormHint = mediaFormHint,
        seriesRoot = seriesRoot,
        arcSubtitle = null,
        seasonHint = seasonHint,
        isFinalSeason = false,
        episodeHint = episodeHint,
        yearHint = null,
        queryCandidates = listOf(seriesRoot).filter { it.isNotBlank() },
        regularSiblingCount = 12,
        siblingMinEpisode = 1,
        siblingMaxEpisode = 12,
        isHeterogeneousFolder = isHeterogeneousFolder,
        normalizedParentDir = normalizedParentDir,
        isGenericFolder = isGenericFolder,
        isSpecial = isSpecial,
    )

    private fun binding(
        seriesTitle: String = "Frieren",
        mediaForm: String = MediaFormHint.TV.name,
        sampleFileTitle: String = "Frieren",
        episodeOffset: Int = 0,
    ): DanmakuFolderBinding = DanmakuFolderBinding(
        sourceId = "test_danmaku_source",
        seriesId = "series_1001",
        seriesTitle = seriesTitle,
        episodeOffset = episodeOffset,
        mediaForm = mediaForm,
        sampleFileTitle = sampleFileTitle,
        updatedAtMs = 1_700_000_000_000L,
    )

    @Test
    fun `canWriteFolderDanmakuBinding rejects null blank folder key and null signals`() {
        val valid = signals()
        assertFalse(canWriteFolderDanmakuBinding(null, valid, 1, 1))
        assertFalse(canWriteFolderDanmakuBinding("", valid, 1, 1))
        assertFalse(canWriteFolderDanmakuBinding("   ", valid, 1, 1))
        assertFalse(canWriteFolderDanmakuBinding("WEBDAV:s1|Anime/Frieren/Season 1", null, 1, 1))
    }

    @Test
    fun `canWriteFolderDanmakuBinding and shouldUseFolderDanmakuBinding reject generic folders`() {
        val genericPaths = listOf(
            "Downloads/Frieren.S01E01.mkv",
            "Movies/Frieren.S01E01.mkv",
            "Anime/Frieren.S01E01.mkv",
            "Videos/Frieren.S01E01.mkv",
            "/Frieren.S01E01.mkv",
            "Frieren.S01E01.mkv",
            "",
            "下载/葬送的芙莉莲 - 01.mkv",
            "番剧/葬送的芙莉莲 - 01.mkv",
            "电影/葬送的芙莉莲 - 01.mkv",
        )
        val cachedBinding = binding(seriesTitle = "Frieren", sampleFileTitle = "Frieren")
        for (path in genericPaths) {
            val fileName = path.substringAfterLast('/').ifBlank { "Frieren.S01E01.mkv" }
            val parsed = MediaIdentityParser.parse(fileName = fileName, logicalPath = path)
            assertTrue(parsed.isGenericFolder, "expected generic folder for path='$path'")
            assertFalse(
                canWriteFolderDanmakuBinding("LOCAL|${parsed.normalizedParentDir}", parsed, 1, 1),
                "write must be blocked for generic path='$path'",
            )
            assertFalse(
                shouldUseFolderDanmakuBinding(cachedBinding, parsed),
                "reuse must be blocked for generic path='$path'",
            )
        }
    }

    @Test
    fun `canWriteFolderDanmakuBinding and shouldUseFolderDanmakuBinding reject heterogeneous multi-series folders`() {
        val mixedSiblings = listOf(
            "Frieren.S01E01.mkv",
            "Dandadan.S01E01.mkv",
        )
        val parsed = MediaIdentityParser.parse(
            fileName = "Frieren.S01E01.mkv",
            logicalPath = "Anime/MixedPack/Frieren.S01E01.mkv",
            siblingFileNames = mixedSiblings,
        )
        assertFalse(parsed.isGenericFolder)
        assertTrue(parsed.isHeterogeneousFolder)
        assertFalse(canWriteFolderDanmakuBinding("WEBDAV:s1|Anime/MixedPack", parsed, 1, 1))
        assertFalse(shouldUseFolderDanmakuBinding(binding(), parsed))

        val explicitGenericOnly = signals(isGenericFolder = true, isHeterogeneousFolder = false)
        val explicitHeteroOnly = signals(isGenericFolder = false, isHeterogeneousFolder = true)
        assertFalse(canWriteFolderDanmakuBinding("WEBDAV:s1|k", explicitGenericOnly, 1, 1))
        assertFalse(canWriteFolderDanmakuBinding("WEBDAV:s1|k", explicitHeteroOnly, 1, 1))
        assertFalse(shouldUseFolderDanmakuBinding(binding(), explicitGenericOnly))
        assertFalse(shouldUseFolderDanmakuBinding(binding(), explicitHeteroOnly))
    }

    @Test
    fun `canWriteFolderDanmakuBinding rejects MOVIE OVA SP and special episodes`() {
        val key = "WEBDAV:s1|Anime/Frieren/Season 1"
        assertFalse(canWriteFolderDanmakuBinding(key, signals(mediaFormHint = MediaFormHint.MOVIE), 1, 1))
        assertFalse(canWriteFolderDanmakuBinding(key, signals(mediaFormHint = MediaFormHint.OVA), 1, 1))
        assertFalse(canWriteFolderDanmakuBinding(key, signals(mediaFormHint = MediaFormHint.SP), 1, 1))
        assertFalse(canWriteFolderDanmakuBinding(key, signals(mediaFormHint = MediaFormHint.TV, isSpecial = true), 1, 1))
        assertFalse(canWriteFolderDanmakuBinding(key, signals(mediaFormHint = MediaFormHint.UNKNOWN, isSpecial = true), 1, 1))

        val parsedMovie = MediaIdentityParser.parse(
            fileName = "Spirited Away The Movie.mkv",
            logicalPath = "Movies/Spirited Away/Spirited Away The Movie.mkv",
        )
        assertEquals(MediaFormHint.MOVIE, parsedMovie.mediaFormHint)
        assertFalse(canWriteFolderDanmakuBinding("WEBDAV:s1|Movies/Spirited Away", parsedMovie, 1, 1))

        val parsedOva = MediaIdentityParser.parse(
            fileName = "Frieren OVA 01.mkv",
            logicalPath = "Anime/Frieren/Season 1/Frieren OVA 01.mkv",
        )
        assertEquals(MediaFormHint.OVA, parsedOva.mediaFormHint)
        assertFalse(canWriteFolderDanmakuBinding(key, parsedOva, 1, 1))

        val parsedSp = MediaIdentityParser.parse(
            fileName = "Frieren SP01.mkv",
            logicalPath = "Anime/Frieren/Season 1/Frieren SP01.mkv",
        )
        assertTrue(parsedSp.isSpecial)
        assertFalse(canWriteFolderDanmakuBinding(key, parsedSp, 1, 1))
    }

    @Test
    fun `canWriteFolderDanmakuBinding requires strictly positive picked and local numeric episodes`() {
        val key = "WEBDAV:s1|Anime/Frieren/Season 1"
        val tvSignals = signals(mediaFormHint = MediaFormHint.TV)
        assertFalse(canWriteFolderDanmakuBinding(key, tvSignals, null, 1))
        assertFalse(canWriteFolderDanmakuBinding(key, tvSignals, 0, 1))
        assertFalse(canWriteFolderDanmakuBinding(key, tvSignals, -1, 1))
        assertFalse(canWriteFolderDanmakuBinding(key, tvSignals, 1, null))
        assertFalse(canWriteFolderDanmakuBinding(key, tvSignals, 1, 0))
        assertFalse(canWriteFolderDanmakuBinding(key, tvSignals, 1, -3))

        assertTrue(canWriteFolderDanmakuBinding(key, tvSignals, 1, 1))
        assertTrue(canWriteFolderDanmakuBinding(key, tvSignals, 13, 1))
        assertTrue(canWriteFolderDanmakuBinding(key, signals(mediaFormHint = MediaFormHint.UNKNOWN), 2, 2))
    }

    @Test
    fun `shouldUseFolderDanmakuBinding blocks null signals and special episodes`() {
        assertFalse(shouldUseFolderDanmakuBinding(binding(), null))
        assertFalse(shouldUseFolderDanmakuBinding(binding(), signals(mediaFormHint = MediaFormHint.TV, isSpecial = true)))
        assertFalse(shouldUseFolderDanmakuBinding(binding(), signals(mediaFormHint = MediaFormHint.UNKNOWN, isSpecial = true)))
    }

    @Test
    fun `shouldUseFolderDanmakuBinding blocks cross-form reuse between movie OVA SP and TV`() {
        val tvSignals = signals(mediaFormHint = MediaFormHint.TV)
        val movieSignals = signals(mediaFormHint = MediaFormHint.MOVIE)
        val ovaSignals = signals(mediaFormHint = MediaFormHint.OVA)
        val spSignals = signals(mediaFormHint = MediaFormHint.SP)

        assertFalse(shouldUseFolderDanmakuBinding(binding(mediaForm = MediaFormHint.MOVIE.name), tvSignals))
        assertFalse(shouldUseFolderDanmakuBinding(binding(mediaForm = MediaFormHint.OVA.name), tvSignals))
        assertFalse(shouldUseFolderDanmakuBinding(binding(mediaForm = MediaFormHint.SP.name), tvSignals))

        assertFalse(shouldUseFolderDanmakuBinding(binding(mediaForm = MediaFormHint.TV.name), movieSignals))
        assertFalse(shouldUseFolderDanmakuBinding(binding(mediaForm = MediaFormHint.TV.name), ovaSignals))
        assertFalse(shouldUseFolderDanmakuBinding(binding(mediaForm = MediaFormHint.TV.name), spSignals))
        assertFalse(shouldUseFolderDanmakuBinding(binding(mediaForm = MediaFormHint.MOVIE.name), movieSignals))
        assertFalse(shouldUseFolderDanmakuBinding(binding(mediaForm = MediaFormHint.UNKNOWN.name), movieSignals))
        assertFalse(shouldUseFolderDanmakuBinding(binding(mediaForm = MediaFormHint.UNKNOWN.name), ovaSignals))
        assertFalse(shouldUseFolderDanmakuBinding(binding(mediaForm = MediaFormHint.UNKNOWN.name), spSignals))

        assertTrue(shouldUseFolderDanmakuBinding(binding(mediaForm = MediaFormHint.TV.name), tvSignals))
        assertTrue(shouldUseFolderDanmakuBinding(binding(mediaForm = MediaFormHint.UNKNOWN.name), tvSignals))
        assertTrue(shouldUseFolderDanmakuBinding(binding(mediaForm = MediaFormHint.TV.name), signals(mediaFormHint = MediaFormHint.UNKNOWN)))
        assertTrue(shouldUseFolderDanmakuBinding(binding(mediaForm = "CORRUPTED_FORM"), tvSignals))
    }

    @Test
    fun `shouldUseFolderDanmakuBinding allows dedicated season folder reuse for matching and numeric-only filenames`() {
        val siblings = listOf(
            "葬送的芙莉莲 - 01.mkv",
            "葬送的芙莉莲 - 02.mkv",
            "葬送的芙莉莲 - 03.mkv",
            "葬送的芙莉莲 - 04.mkv",
        )
        val ep1 = MediaIdentityParser.parse(
            fileName = "葬送的芙莉莲 - 01.mkv",
            logicalPath = "Anime/葬送的芙莉莲/Season 1/葬送的芙莉莲 - 01.mkv",
            siblingFileNames = siblings,
        )
        val ep2 = MediaIdentityParser.parse(
            fileName = "葬送的芙莉莲 - 02.mkv",
            logicalPath = "Anime/葬送的芙莉莲/Season 1/葬送的芙莉莲 - 02.mkv",
            siblingFileNames = siblings,
        )
        val season1Key = assertNotNull(buildScopedFolderCacheKey("WEBDAV:s1", ep1.normalizedParentDir))
        assertTrue(canWriteFolderDanmakuBinding(season1Key, ep1, pickedNumericEpisode = 1, localNumericEpisode = 1))

        val folderBinding = binding(
            seriesTitle = "葬送的芙莉莲",
            mediaForm = MediaFormHint.TV.name,
            sampleFileTitle = "葬送的芙莉莲",
        )
        assertTrue(shouldUseFolderDanmakuBinding(folderBinding, ep2))

        val numericOnlyEp = MediaIdentityParser.parse(
            fileName = "02.mkv",
            logicalPath = "Anime/葬送的芙莉莲/Season 1/02.mkv",
            siblingFileNames = listOf("01.mkv", "02.mkv", "03.mkv"),
        )
        assertTrue(shouldUseFolderDanmakuBinding(folderBinding, numericOnlyEp))

        val season2Ep = MediaIdentityParser.parse(
            fileName = "葬送的芙莉莲 - 01.mkv",
            logicalPath = "Anime/葬送的芙莉莲/Season 2/葬送的芙莉莲 - 01.mkv",
            siblingFileNames = siblings,
        )
        val season2Key = assertNotNull(buildScopedFolderCacheKey("WEBDAV:s1", season2Ep.normalizedParentDir))
        assertNotEquals(season1Key, season2Key)
    }

    @Test
    fun `shouldUseFolderDanmakuBinding rejects unrelated same-script titles and allows overlap or cross-script matches`() {
        // Completely different CJK title in same folder -> rejected
        val unrelatedCjk = signals(
            fileName = "胆大党 - 02.mkv",
            seriesRoot = "葬送的芙莉莲",
        )
        assertFalse(
            shouldUseFolderDanmakuBinding(
                binding(seriesTitle = "葬送的芙莉莲", sampleFileTitle = "葬送的芙莉莲"),
                unrelatedCjk,
            ),
        )

        // Completely different Latin title against Latin cached title -> rejected
        val unrelatedLatin = signals(
            fileName = "Dandadan.S01E02.mkv",
            seriesRoot = "葬送的芙莉莲",
        )
        assertFalse(
            shouldUseFolderDanmakuBinding(
                binding(seriesTitle = "Frieren", sampleFileTitle = ""),
                unrelatedLatin,
            ),
        )

        // Pure Latin filename against CJK seriesTitle but conflicting Latin sampleFileTitle -> rejected
        assertFalse(
            shouldUseFolderDanmakuBinding(
                binding(seriesTitle = "葬送的芙莉莲", sampleFileTitle = "Frieren"),
                unrelatedLatin,
            ),
        )

        // Pure Latin filename against CJK seriesTitle but conflicting Latin signals.seriesRoot -> rejected
        val latinRootMismatch = signals(
            fileName = "Dandadan.S01E02.mkv",
            seriesRoot = "Frieren",
        )
        assertFalse(
            shouldUseFolderDanmakuBinding(
                binding(seriesTitle = "葬送的芙莉莲", sampleFileTitle = ""),
                latinRootMismatch,
            ),
        )

        // Pure Latin filename inside CJK-named dedicated folder (cross-script bilingual naming) -> allowed
        val bilingualLatinFile = signals(
            fileName = "Sousou.no.Frieren.S01E02.mkv",
            seriesRoot = "葬送的芙莉莲",
        )
        assertTrue(
            shouldUseFolderDanmakuBinding(
                binding(seriesTitle = "葬送的芙莉莲", sampleFileTitle = "葬送的芙莉莲"),
                bilingualLatinFile,
            ),
        )

        // Overlap via sampleFileTitle rescues match even when seriesTitle and seriesRoot differ
        val sampleMatch = signals(
            fileName = "Frieren.S01E03.mkv",
            seriesRoot = "葬送的芙莉莲",
        )
        assertTrue(
            shouldUseFolderDanmakuBinding(
                binding(seriesTitle = "葬送的芙莉莲", sampleFileTitle = "Frieren"),
                sampleMatch,
            ),
        )

        // Overlap via signals.seriesRoot rescues match even when cached seriesTitle is localized differently
        val rootMatch = signals(
            fileName = "Frieren.S01E03.mkv",
            seriesRoot = "Frieren Beyond Journeys End",
        )
        assertTrue(
            shouldUseFolderDanmakuBinding(
                binding(seriesTitle = "葬送的芙莉莲", sampleFileTitle = ""),
                rootMatch,
            ),
        )

        // Traditional/Simplified CJK overlap folds cleanly and passes threshold
        val traditionalVariant = signals(
            fileName = "進擊的巨人 - 02.mkv",
            seriesRoot = "进击的巨人",
        )
        assertTrue(
            shouldUseFolderDanmakuBinding(
                binding(seriesTitle = "进击的巨人", sampleFileTitle = ""),
                traditionalVariant,
            ),
        )
    }

    @Test
    fun `shouldUseFolderDanmakuBinding enforces character overlap threshold boundary`() {
        // 1 shared char out of min(4, 4) = 0.25 < 0.34 -> rejected
        val lowOverlap = signals(
            fileName = "abcd - 02.mkv",
            seriesRoot = "axyz",
        )
        assertFalse(
            shouldUseFolderDanmakuBinding(
                binding(seriesTitle = "axyz", sampleFileTitle = ""),
                lowOverlap,
            ),
        )

        // 2 shared chars out of min(5, 5) = 0.40 >= 0.34 -> accepted
        val sufficientOverlap = signals(
            fileName = "abxyz - 02.mkv",
            seriesRoot = "abqrs",
        )
        assertTrue(
            shouldUseFolderDanmakuBinding(
                binding(seriesTitle = "abqrs", sampleFileTitle = ""),
                sufficientOverlap,
            ),
        )
    }
}
