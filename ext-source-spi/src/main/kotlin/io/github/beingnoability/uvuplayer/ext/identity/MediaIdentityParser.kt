package io.github.beingnoability.uvuplayer.ext.identity

public object MediaIdentityParser {
    private val mediaExtensions = setOf(
        "mkv", "mp4", "avi", "ts", "m2ts", "mts", "webm", "flv",
        "mov", "wmv", "rmvb", "rm", "m4v", "mpg", "mpeg", "vob", "ogm", "3gp",
    )

    public fun foldCjkVariants(input: String): String {
        if (input.isEmpty()) return input
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val mapped = when {
                ch in '\uFF01'..'\uFF5E' -> (ch.code - 0xFEE0).toChar()
                ch == '\u3000' -> ' '
                else -> MediaIdentityCjkLexicon.cjkFoldTable[ch] ?: ch
            }
            sb.append(mapped)
        }
        return sb.toString()
    }

    public fun normalizeForMatch(input: String): String {
        val folded = foldCjkVariants(input).lowercase()
        val sb = StringBuilder(folded.length)
        for (ch in folded) {
            if (ch.isLetterOrDigit() || MediaIdentityCjkLexicon.isCjkScriptChar(ch)) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private val animeCategoryFolders = MediaIdentityCjkLexicon.animeCategoryFolders
    private val realCategoryFolders = MediaIdentityCjkLexicon.realCategoryFolders
    private val movieCategoryFolders = MediaIdentityCjkLexicon.movieCategoryFolders
    private val infraSegments = setOf(
        "openlist", "alist", "dav", "webdav", "media", "video", "videos", "downloads", "download",
        "dcim", "shared", "share", "nas", "mnt", "storage", "emulated", "0", "local", "root", "tmp", "temp",
    )
    private val genericFolderNames: Set<String> = buildSet {
        addAll(animeCategoryFolders)
        addAll(realCategoryFolders)
        addAll(movieCategoryFolders)
        addAll(infraSegments)
        addAll(MediaIdentityCjkLexicon.extraGenericFolderTerms)
    }

    private val techSingleTokens: Set<String> = buildSet {
        addAll(
            setOf(
                "4k", "8k", "2160p", "1440p", "1080p", "720p", "576p", "480p", "uhd", "fhd", "hd",
                "hdr", "hdr10", "hdr10+", "dv", "dovi", "dolby", "vision", "sdr", "hlg", "pq",
                "hi10p", "hi10", "10bit", "8bit", "ma10p", "ma444", "444", "yuv420p10",
                "bdrip", "webrip", "web-dl", "webdl", "remux", "bluray", "blu-ray", "bdmv", "dvdrip", "hdtv", "tvrip",
                "x264", "x265", "h264", "h265", "h.264", "h.265", "hevc", "avc", "av1", "vp9", "mpeg2", "vc1",
                "flac", "aac", "ac3", "eac3", "ddp", "dd+", "ddp5.1", "dts", "dts-hd", "dtshd", "truehd", "atmos", "opus", "mp3", "lpcm", "pcm", "2.0", "5.1", "7.1", "2audio", "dual",
                "chs", "cht", "gb", "big5", "sc", "tc", "jp", "jpn", "chi", "zho", "eng", "jpsc", "jptc", "chs&jap", "cht&jap",
                "sub", "subs", "raw", "raws", "ass", "ssa", "srt", "pgs", "sup", "vobsub",
                "60fps", "120fps",
                "baha", "cr", "nf", "netflix", "amzn", "amazon", "b-global", "bilibili", "bili", "iqiyi", "youku", "disney+", "dsnp", "atvp",
                "dbd-raws", "dbd", "vcb-studio", "vcb-s", "vcb", "ani", "lolihouse", "nekomoe", "airota", "beansub",
                "fzsd", "mawen1250", "ank-raws", "reinforce", "snow-raws", "subpig", "kisssub", "sweetsub", "sakurato",
                "ktxp", "dmhy", "lilith-raws", "nc-raws", "subsplease", "erai-raws", "ember", "judas", "yameii",
                "vodes", "kamigami", "sumisora", "t.h.x", "u2-rip", "moozzi2", "beatrice-raws", "ohys-raws",
                "zero-raws", "leopard-raws", "philosophy-raws", "sgs", "mce", "opfans", "dmg", "hysub", "mingy",
            ),
        )
        addAll(MediaIdentityCjkLexicon.cjkTechTokens)
    }

    private val bracketRegex = Regex("""\[([^\[\]]+)\]""")
    private val fullBracketRegex = Regex("""【([^【】]+)】""")
    private val crcRegex = Regex("""^[0-9A-Fa-f]{8}$""")
    private val yearExactRegex = Regex("""^(19[6-9]\d|20[0-3]\d)$""")
    private val yearAnywhereRegex = Regex("""(?:^|[\s(\[【.\-_])(19[6-9]\d|20[0-3]\d)(?:$|[\s)\]】.\-_])""")
    private val epBracketRegex = Regex("""^(?:EP?|第)?0*(\d{1,3})(?:\s*[-~]\s*\d{1,3})?(?:v\d+)?(?:集|话|話)?$""", RegexOption.IGNORE_CASE)
    private val techSplitRegex = Regex("""[\s_\-&+/,]+""")
    private val seasonSubfolderRegex = Regex(
        """(?i)(?:第\s*([一二三四五六七八九十\d]{1,2})\s*[季部期]|Season\s*(\d{1,2})|\bS0?(\d{1,2})\b|最终季|最終季|Final(?:\s+Season)?|完结篇|完結篇)""",
    )
    private val partSegmentRegex = Regex(
        """(?i)(?:\b(?:Part|Cour)\s*[-_. ]*([1-4]|IV|III|II|I)\b|第\s*([一二三四1-4])\s*(?:部分|クール)|(上|下)半季|(前|后|後)(?:篇|编|編)|(?:^|[\s._\-(\[【])(前|后|後)半(?:$|[\s._\-)\]】季篇]))""",
    )
    private val movieKeywordRegex = Regex("""(?i)(?:剧场版|劇場版|新剧场版|新劇場版|电影版|電影版|\bthe\s+movie\b|\bmovie\b)""")
    private val ovaKeywordRegex = Regex("""(?i)(?:\bova\b|\boad\b)""")
    private val spKeywordRegex = Regex("""(?i)(?:\bsp\d*\b|\bspecials?\b|特典|番外|特别篇|特別篇)""")
    private val extraFileRegex = Regex("""(?i)(?:^|[\s.\-_\[【(（])(?:ncop\d*|nced\d*|op\d*|ed\d*|pv\d*|cm\d*|menu\d*|menus|trailer|teaser|preview|creditless|interview|iv\d*|特典|预告|預告|花絮|映像特典|sp\d*|ova\d*|oad\d*|s00e\d+)(?:$|[\s.\-_\]】)）])""")
    private val releaseGroupHintRegex = Regex("""(?i)(?:字幕|压制|壓制|搬运|搬運|合集|工作室|学园|學園|sub|subs|raw|raws|team|studio|rip|fansub|house)$""")
    private val versionTokenRegex = Regex("""\s*\d+\.\d+(?:\+\d+\.\d+)?""")
    private val gluedAcronymPrefixRegex = Regex("""^([A-Za-z]{2,6})(?=[\u4E00-\u9FFF])""")
    private val cutTechTailRegex = Regex("""(?i)(?:[\s.\-_]+(?:2160p|1440p|1080p|720p|480p|4k|8k|hdr10\+?|hdr|dv|dovi|bdrip|webrip|web-?dl|remux|bluray|blu-?ray|x264|x265|hevc|avc|av1|10bit|hi10p|flac|aac|ddp|truehd|atmos).*$)""")
    private val cutEpisodeTailRegex = Regex("""(?i)(?:(?:^|[\s.\-_]+)(?:S\d{1,2}\s*E\d{1,3}(?:\.5)?|S\d{1,2}\s+\d{1,3}|\bEP?\s*\d{1,3}(?:\.5)?\b|第\s*\d{1,3}(?:\.5)?\s*[话話集]|(?:SP|OVA|OAD)\s*\d{1,3}\b).*$)""")
    private val trailingBareEpRegex = Regex("""(?:\s+[-_]\s*\d{1,3}(?:\.5)?(?:v\d+)?|\s+\d{2,3}(?:\.5)?(?:v\d+)?)$""")
    private val multiSpaceRegex = Regex("""\s+""")

    private enum class BracketKind {
        RELEASE_TAG, MEDIA_FORM, SEASON, EPISODE, YEAR, CRC, TITLE_CANDIDATE
    }

    private data class ParsedFileName(
        val title: String,
        val extraTitles: List<String> = emptyList(),
        val seasonHint: Int?,
        val partHint: Int? = null,
        val isFinalSeason: Boolean,
        val mediaFormHint: MediaFormHint,
        val yearHint: Int?,
    )

    private data class ParsedFolderContext(
        val cleanPath: String,
        val normalizedParentDir: String,
        val categoryHint: MediaCategoryHint,
        val meaningfulParents: List<String>,
        val isGenericFolder: Boolean,
    )

    private data class ResolvedSeasonAndEpisode(
        val seriesRoot: String,
        val arcSubtitle: String?,
        val seasonHint: Int?,
        val partHint: Int?,
        val isFinalSeason: Boolean,
        val episodeHint: Int?,
        val mediaFormHint: MediaFormHint,
        val yearHint: Int?,
        val isSpecial: Boolean,
        val specialIndex: Int?,
        val episodeDecimalHint: Double?,
    )

    private data class SiblingFolderSummary(
        val regularSiblingCount: Int,
        val siblingMinEpisode: Int?,
        val siblingMaxEpisode: Int?,
        val isHeterogeneousFolder: Boolean,
    )

    /** 安全去除目录序数前缀（`4.第三季 游郭篇 -> 第三季 游郭篇`），绝不误伤 `2.5次元的诱惑` 或 `1.11`。 */
    public fun stripSafeOrdinalPrefix(segment: String): String {
        val trimmed = segment.trim()
        val dotIdx = trimmed.indexOf('.')
        if (dotIdx !in 1..2) return trimmed
        val prefix = trimmed.substring(0, dotIdx)
        if (!prefix.all { it in '0'..'9' }) return trimmed
        if (dotIdx + 1 >= trimmed.length) return trimmed
        // 小数点后紧跟数字（如 2.5次元的诱惑 / 1.11）严禁剥离！
        if (trimmed[dotIdx + 1] in '0'..'9') return trimmed
        return trimmed.substring(dotIdx + 1).trim()
    }

    private fun stripKnownExtension(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex) return name
        val ext = name.substring(dot + 1).lowercase()
        return if (ext in mediaExtensions) name.substring(0, dot) else name
    }

    private fun parseCjkOrDigitInt(token: String): Int? =
        token.toIntOrNull() ?: MediaIdentityCjkLexicon.parseCjkDigit(token)

    private fun extractSeasonFromSegment(text: String): Pair<Int?, Boolean> {
        val folded = foldCjkVariants(text)
        val isFinal = MediaIdentityCjkLexicon.isFinalSeasonText(folded) ||
            Regex("(?i)\\bfinal(?:\\s+season)?\\b").containsMatchIn(folded)
        val m = seasonSubfolderRegex.find(folded)
        val num = m?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }?.let(::parseCjkOrDigitInt)
        return num to isFinal
    }

    public fun extractPartHint(text: String): Int? {
        val folded = foldCjkVariants(text)
        val m = partSegmentRegex.find(folded) ?: return null
        val g1 = m.groupValues.getOrNull(1)?.trim().orEmpty()
        if (g1.isNotEmpty()) {
            return when (g1.uppercase()) {
                "1", "I" -> 1
                "2", "II" -> 2
                "3", "III" -> 3
                "4", "IV" -> 4
                else -> g1.toIntOrNull()
            }
        }
        val g2 = m.groupValues.getOrNull(2)?.trim().orEmpty()
        if (g2.isNotEmpty()) return parseCjkOrDigitInt(g2)
        val g3 = m.groupValues.getOrNull(3)?.trim().orEmpty()
        MediaIdentityCjkLexicon.parseCjkPartDirection(g3)?.let { return it }
        val g4 = m.groupValues.getOrNull(4)?.trim().orEmpty()
        MediaIdentityCjkLexicon.parseCjkPartDirection(g4)?.let { return it }
        val g5 = m.groupValues.getOrNull(5)?.trim().orEmpty()
        MediaIdentityCjkLexicon.parseCjkPartDirection(g5)?.let { return it }
        return null
    }

    private fun extractYear(text: String): Int? =
        yearAnywhereRegex.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun detectFormFromText(text: String, allowMixedTvMovie: Boolean): MediaFormHint {
        val folded = foldCjkVariants(text)
        val hasMovie = movieKeywordRegex.containsMatchIn(folded)
        val hasTv = Regex("(?i)(?:^|[^A-Za-z])tv(?:版|$|[^A-Za-z])").containsMatchIn(folded)
        if (hasMovie && hasTv && !allowMixedTvMovie) {
            return MediaFormHint.UNKNOWN
        }
        return when {
            hasMovie -> MediaFormHint.MOVIE
            ovaKeywordRegex.containsMatchIn(folded) -> MediaFormHint.OVA
            spKeywordRegex.containsMatchIn(folded) -> MediaFormHint.SP
            hasTv -> MediaFormHint.TV
            else -> MediaFormHint.UNKNOWN
        }
    }

    private fun classifyBracket(inner: String, isFirst: Boolean, hasOutsideText: Boolean): BracketKind {
        val t = inner.trim()
        if (t.isEmpty()) return BracketKind.RELEASE_TAG
        if (crcRegex.matches(t)) return BracketKind.CRC
        if (yearExactRegex.matches(t)) return BracketKind.YEAR
        epBracketRegex.matchEntire(t)?.let { m ->
            val n = m.groupValues[1].toIntOrNull()
            if (n != null && n > 0 && n !in setOf(480, 720, 1080, 2160)) return BracketKind.EPISODE
        }
        val foldedLower = foldCjkVariants(t).lowercase()
        if (foldedLower in techSingleTokens) return BracketKind.RELEASE_TAG
        val parts = foldedLower.split(techSplitRegex).filter { it.isNotEmpty() }
        if (parts.isNotEmpty() && parts.all { it in techSingleTokens || crcRegex.matches(it) || yearExactRegex.matches(it) }) {
            return BracketKind.RELEASE_TAG
        }
        if (releaseGroupHintRegex.containsMatchIn(foldedLower) && t.length <= 24) {
            return BracketKind.RELEASE_TAG
        }
        val (sNum, isFin) = extractSeasonFromSegment(t)
        val partNum = extractPartHint(t)
        if ((sNum != null || isFin || partNum != null) && t.length <= 18) {
            val remainder = partSegmentRegex.replace(seasonSubfolderRegex.replace(foldCjkVariants(t), ""), "").trim()
            if (remainder.isEmpty()) return BracketKind.SEASON
        }
        if (t.length <= 16 && detectFormFromText(t, allowMixedTvMovie = true) != MediaFormHint.UNKNOWN) {
            val remainder = movieKeywordRegex.replace(
                ovaKeywordRegex.replace(spKeywordRegex.replace(foldCjkVariants(t), ""), ""),
                "",
            ).trim()
            if (remainder.isEmpty()) return BracketKind.MEDIA_FORM
        }
        if (isFirst && hasOutsideText && t.length <= 28 && !t.any { MediaIdentityCjkLexicon.isCjkIdeograph(it) && t.length > 8 }) {
            return BracketKind.RELEASE_TAG
        }
        return BracketKind.TITLE_CANDIDATE
    }

    private fun hasMeaningfulTitleChars(text: String): Boolean {
        var asciiLetters = 0
        for (ch in text) {
            if (MediaIdentityCjkLexicon.isCjkScriptChar(ch)) return true
            if (ch in 'A'..'Z' || ch in 'a'..'z') {
                asciiLetters++
                if (asciiLetters >= 2) return true
            }
        }
        return false
    }

    private fun parseFileNameCore(rawFileName: String): ParsedFileName {
        val stem = stripKnownExtension(rawFileName).trim()
        if (stem.isEmpty()) return ParsedFileName("", emptyList(), null, null, false, MediaFormHint.UNKNOWN, null)

        var seasonHint: Int? = EpisodeNumberExtractor.extractSeason(rawFileName)
        var partHint: Int? = extractPartHint(stem)
        var isFinal = false
        var formHint = MediaFormHint.UNKNOWN
        var yearHint = extractYear(stem)

        // 先检测【...】是否应保留（如【我推的孩子】官名保护）
        val withoutSquare = bracketRegex.replace(stem, " ")
        val withoutBoth = fullBracketRegex.replace(withoutSquare, " ")
        val outsideHasMeaningful = hasMeaningfulTitleChars(
            cutEpisodeTailRegex.replace(cutTechTailRegex.replace(withoutBoth, ""), ""),
        )

        var working = stem
        val fullMatches = fullBracketRegex.findAll(stem).toList()
        if (fullMatches.isNotEmpty()) {
            val sb = StringBuilder()
            var last = 0
            for (m in fullMatches) {
                sb.append(stem, last, m.range.first)
                val inner = m.groupValues[1].trim()
                val looksLikeGroupOrTag = releaseGroupHintRegex.containsMatchIn(foldCjkVariants(inner)) ||
                    classifyBracket(inner, isFirst = m.range.first == 0, hasOutsideText = false) == BracketKind.RELEASE_TAG
                if (outsideHasMeaningful && looksLikeGroupOrTag) {
                    sb.append(' ')
                } else {
                    // 保留官名【我推的孩子】
                    sb.append(m.value)
                }
                last = m.range.last + 1
            }
            sb.append(stem, last, stem.length)
            working = sb.toString()
        }

        val rawOutside = bracketRegex.replace(working, " ")
        val cleanedOutside = cleanOutsideTitleFragment(rawOutside)
        val hasOutside = hasMeaningfulTitleChars(cleanedOutside)

        val matches = bracketRegex.findAll(working).toList()
        val rescuedTitles = mutableListOf<String>()
        matches.forEachIndexed { idx, m ->
            val inner = m.groupValues[1].trim()
            when (classifyBracket(inner, isFirst = idx == 0, hasOutsideText = hasOutside)) {
                BracketKind.YEAR -> if (yearHint == null) yearHint = inner.toIntOrNull()
                BracketKind.SEASON -> {
                    val (s, fin) = extractSeasonFromSegment(inner)
                    if (seasonHint == null && s != null) seasonHint = s
                    if (partHint == null) partHint = extractPartHint(inner)
                    if (fin) isFinal = true
                }
                BracketKind.MEDIA_FORM -> {
                    val f = detectFormFromText(inner, allowMixedTvMovie = true)
                    if (formHint == MediaFormHint.UNKNOWN && f != MediaFormHint.UNKNOWN) formHint = f
                }
                BracketKind.TITLE_CANDIDATE -> rescuedTitles += inner
                BracketKind.RELEASE_TAG, BracketKind.EPISODE, BracketKind.CRC -> Unit
            }
        }

        var extraTitles: List<String> = emptyList()
        val chosenTitle = when {
            hasOutside -> cleanedOutside
            rescuedTitles.isNotEmpty() -> {
                val filtered = if (rescuedTitles.size > 1 &&
                    rescuedTitles.first().none(MediaIdentityCjkLexicon::isCjkIdeograph) &&
                    rescuedTitles.first().length <= 24
                ) {
                    rescuedTitles.drop(1)
                } else {
                    rescuedTitles
                }
                val cleaned = filtered.map(::cleanOutsideTitleFragment).filter { it.isNotEmpty() }
                if (cleaned.size > 1) {
                    extraTitles = cleaned.drop(1)
                }
                cleaned.firstOrNull().orEmpty()
            }
            else -> ""
        }

        if (chosenTitle.isNotEmpty()) {
            val (s, fin) = extractSeasonFromSegment(chosenTitle)
            if (seasonHint == null && s != null) seasonHint = s
            if (partHint == null) partHint = extractPartHint(chosenTitle)
            if (fin) isFinal = true
            if (formHint == MediaFormHint.UNKNOWN) {
                formHint = detectFormFromText(chosenTitle, allowMixedTvMovie = true)
            }
        }
        return ParsedFileName(
            title = chosenTitle,
            extraTitles = extraTitles,
            seasonHint = seasonHint,
            partHint = partHint,
            isFinalSeason = isFinal,
            mediaFormHint = formHint,
            yearHint = yearHint,
        )
    }

    private fun cleanOutsideTitleFragment(raw: String): String {
        var s = raw
        s = cutEpisodeTailRegex.replace(s, "")
        s = cutTechTailRegex.replace(s, "")
        s = s.replace('_', ' ')
        s = multiSpaceRegex.replace(s, " ").trim()
        // 去除前导孤立集号（如 `01 标题` -> `标题`）
        val leadNum = Regex("""^0?\d{1,3}(?:v\d+)?\s+(?:-\s*)?""").find(s)
        if (leadNum != null) {
            val rest = s.substring(leadNum.range.last + 1).trim()
            if (hasMeaningfulTitleChars(rest)) s = rest
        }
        s = trailingBareEpRegex.replace(s, "")
        s = s.trim(' ', '-', '·', '.')
        // 清理结尾残留年份括号 `(2023)`
        s = Regex("""\s*\((?:19[6-9]\d|20[0-3]\d)\)\s*$""").replace(s, "").trim()
        return s
    }

    private fun isSeasonOrFormSubfolder(cleanSeg: String): Boolean {
        val folded = foldCjkVariants(cleanSeg)
        val lower = folded.lowercase()
        if (lower in MediaIdentityCjkLexicon.seasonOrFormSubfolderTerms) {
            return true
        }
        if (folded.contains(MediaIdentityCjkLexicon.MOVIE_TERM) && folded.length <= 12) return true
        val (sNum, isFin) = extractSeasonFromSegment(folded)
        if (sNum != null || isFin) {
            // `第三季 游郭篇`、`第二季 双月骑士`、`第二季`、`Season 2`、`最终季` 均为季/篇章子目录
            val prefixStripped = seasonSubfolderRegex.find(folded)?.range?.first ?: -1
            if (prefixStripped <= 2) return true
        }
        if (extractPartHint(folded) != null) {
            val partStart = partSegmentRegex.find(folded)?.range?.first ?: -1
            if (partStart <= 2) return true
        }
        return false
    }

    private fun extractArcSubtitleFromSubfolder(cleanSeg: String): String? {
        var remainder = seasonSubfolderRegex.replace(cleanSeg, " ")
        remainder = partSegmentRegex.replace(remainder, " ")
        remainder = Regex("""(?i)(?:旧?tv|剧场版|劇場版|新剧场版|ova|oad|sp|specials?|特典|\+)""").replace(remainder, " ")
        remainder = multiSpaceRegex.replace(remainder, " ").trim(' ', '-', '_', '·', '(', ')', '（', '）')
        if (remainder.isEmpty()) return null
        if (!hasMeaningfulTitleChars(remainder)) return null
        // 排除纯描述词
        val lower = foldCjkVariants(remainder).lowercase()
        if (lower in MediaIdentityCjkLexicon.descriptiveSubfolderTerms) return null
        return remainder
    }

    private fun generateTitleAliases(title: String): List<String> {
        val result = LinkedHashSet<String>()
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return emptyList()
        result += trimmed

        // 版本号剥离（如 1.11 / 2.22 / 3.0+1.01）
        val withoutVersion = versionTokenRegex.replace(trimmed, "").let { multiSpaceRegex.replace(it, " ").trim() }
        val withoutAcronymAndVersion = gluedAcronymPrefixRegex.replace(withoutVersion, "").trim()
        val withoutAcronym = gluedAcronymPrefixRegex.replace(trimmed, "").trim()

        if (withoutAcronymAndVersion.isNotEmpty() && withoutAcronymAndVersion != trimmed) {
            result += withoutAcronymAndVersion
        }
        if (withoutVersion.isNotEmpty() && withoutVersion != trimmed) {
            result += withoutVersion
        }
        if (withoutAcronym.isNotEmpty() && withoutAcronym != trimmed) {
            result += withoutAcronym
        }
        // 保护【我推的孩子】的同时补充去括号别名供宽松检索兜底
        if (trimmed.startsWith("【") && trimmed.endsWith("】") && trimmed.length > 2) {
            result += trimmed.substring(1, trimmed.length - 1).trim()
        }
        return result.toList()
    }

    private fun titleOverlapRatio(a: String, b: String): Double {
        val na = normalizeForMatch(a)
        val nb = normalizeForMatch(b)
        if (na.isEmpty() || nb.isEmpty()) return 0.0
        if (na == nb) return 1.0
        val shorter = if (na.length <= nb.length) na else nb
        val longer = if (na.length <= nb.length) nb else na
        if (longer.contains(shorter)) return shorter.length.toDouble() / longer.length.toDouble()
        val setA = na.toSet()
        val setB = nb.toSet()
        val common = setA.count { it in setB }
        return common.toDouble() / maxOf(setA.size, setB.size).toDouble()
    }

    public fun parse(
        fileName: String,
        logicalPath: String = "",
        siblingFileNames: List<String> = emptyList(),
    ): MediaIdentitySignals {
        val effectiveFileName = fileName.trim().ifEmpty {
            logicalPath.replace('\\', '/').substringAfterLast('/').trim()
        }
        val folder = parseFolderContext(logicalPath)
        val parsedFile = parseFileNameCore(effectiveFileName)
        val resolved = resolveSeasonAndEpisode(effectiveFileName, parsedFile, folder)
        val siblings = analyzeSiblingFiles(siblingFileNames)
        val queryCandidates = aggregateQueryCandidates(parsedFile, resolved)

        return MediaIdentitySignals(
            fileName = effectiveFileName,
            logicalPath = folder.cleanPath,
            categoryHint = folder.categoryHint,
            mediaFormHint = resolved.mediaFormHint,
            seriesRoot = resolved.seriesRoot,
            arcSubtitle = resolved.arcSubtitle,
            seasonHint = resolved.seasonHint,
            isFinalSeason = resolved.isFinalSeason,
            episodeHint = resolved.episodeHint,
            yearHint = resolved.yearHint,
            queryCandidates = queryCandidates,
            regularSiblingCount = siblings.regularSiblingCount,
            siblingMinEpisode = siblings.siblingMinEpisode,
            siblingMaxEpisode = siblings.siblingMaxEpisode,
            isHeterogeneousFolder = siblings.isHeterogeneousFolder,
            normalizedParentDir = folder.normalizedParentDir,
            isGenericFolder = folder.isGenericFolder,
            partHint = resolved.partHint,
            isSpecial = resolved.isSpecial,
            specialIndex = resolved.specialIndex,
            episodeDecimalHint = resolved.episodeDecimalHint,
        )
    }

    private fun parseFolderContext(logicalPath: String): ParsedFolderContext {
        val cleanPath = logicalPath.replace('\\', '/').replace(Regex("/+"), "/").trim('/')
        val allSegments = if (cleanPath.isEmpty()) emptyList() else cleanPath.split('/').filter { it.isNotBlank() }
        val parentSegments = if (allSegments.size >= 2) allSegments.dropLast(1) else emptyList()
        val normalizedParentDir = parentSegments.joinToString("/")

        // 1. 顶级库类别检测（深度更近的显式分类优先）
        var categoryHint = MediaCategoryHint.AUTO
        for (seg in parentSegments) {
            val lower = foldCjkVariants(stripSafeOrdinalPrefix(seg)).lowercase()
            when {
                lower in animeCategoryFolders -> categoryHint = MediaCategoryHint.ANIME
                lower in realCategoryFolders -> categoryHint = MediaCategoryHint.REAL
                lower in movieCategoryFolders -> categoryHint = MediaCategoryHint.MOVIE
            }
        }

        // 2. 以最后一个基建/顶级库目录为硬边界，仅保留边界之后的子目录
        var lastBoundaryIdx = -1
        for (i in parentSegments.indices) {
            val lower = foldCjkVariants(stripSafeOrdinalPrefix(parentSegments[i])).lowercase()
            if (lower in infraSegments ||
                lower in animeCategoryFolders ||
                lower in realCategoryFolders ||
                lower in movieCategoryFolders
            ) {
                lastBoundaryIdx = i
            }
        }
        val meaningfulParents = if (lastBoundaryIdx >= 0) {
            parentSegments.subList(lastBoundaryIdx + 1, parentSegments.size)
        } else {
            parentSegments
        }

        val leafParentClean = parentSegments.lastOrNull()?.let { foldCjkVariants(stripSafeOrdinalPrefix(it)).lowercase() }.orEmpty()
        val isGenericFolder = parentSegments.isEmpty() ||
            meaningfulParents.isEmpty() ||
            leafParentClean in genericFolderNames

        return ParsedFolderContext(
            cleanPath = cleanPath,
            normalizedParentDir = normalizedParentDir,
            categoryHint = categoryHint,
            meaningfulParents = meaningfulParents,
            isGenericFolder = isGenericFolder,
        )
    }

    private fun resolveSeasonAndEpisode(
        effectiveFileName: String,
        parsedFile: ParsedFileName,
        folder: ParsedFolderContext,
    ): ResolvedSeasonAndEpisode {
        val specialInfo = EpisodeNumberExtractor.extractSpecialInfo(effectiveFileName)
        val episodeDecimalHint = EpisodeNumberExtractor.extractFractionalEpisode(effectiveFileName)
        val episodeHint = if (specialInfo != null || episodeDecimalHint != null) {
            null
        } else {
            EpisodeNumberExtractor.extractEpisode(effectiveFileName)
        }

        var seriesRoot = ""
        var arcSubtitle: String? = null
        var seasonHint = parsedFile.seasonHint
        var partHint = parsedFile.partHint
        var isFinalSeason = parsedFile.isFinalSeason
        var mediaFormHint = when {
            specialInfo != null && (specialInfo.kind == "OVA" || specialInfo.kind == "OAD") -> MediaFormHint.OVA
            specialInfo != null -> MediaFormHint.SP
            else -> parsedFile.mediaFormHint
        }
        var yearHint = parsedFile.yearHint

        if (folder.meaningfulParents.isNotEmpty()) {
            val nearest = stripSafeOrdinalPrefix(folder.meaningfulParents.last())
            if (yearHint == null) yearHint = extractYear(nearest)
            val (sNum, isFin) = extractSeasonFromSegment(nearest)
            if (seasonHint == null && sNum != null) seasonHint = sNum
            if (partHint == null) partHint = extractPartHint(nearest)
            if (isFin) isFinalSeason = true
            if (mediaFormHint == MediaFormHint.UNKNOWN) {
                mediaFormHint = detectFormFromText(nearest, allowMixedTvMovie = false)
            }

            if (isSeasonOrFormSubfolder(nearest)) {
                arcSubtitle = extractArcSubtitleFromSubfolder(nearest)
                if (folder.meaningfulParents.size >= 2) {
                    val gp = stripSafeOrdinalPrefix(folder.meaningfulParents[folder.meaningfulParents.size - 2])
                    if (yearHint == null) yearHint = extractYear(gp)
                    val (gpSeason, gpFin) = extractSeasonFromSegment(gp)
                    if (seasonHint == null && gpSeason != null) seasonHint = gpSeason
                    if (gpFin) isFinalSeason = true
                    seriesRoot = cleanOutsideTitleFragment(gp)
                }
            } else {
                seriesRoot = cleanOutsideTitleFragment(nearest)
            }
        }

        if (seriesRoot.isEmpty()) seriesRoot = parsedFile.title
        if (mediaFormHint == MediaFormHint.UNKNOWN && folder.categoryHint == MediaCategoryHint.MOVIE && episodeHint == null) {
            mediaFormHint = MediaFormHint.MOVIE
        }

        return ResolvedSeasonAndEpisode(
            seriesRoot = seriesRoot,
            arcSubtitle = arcSubtitle,
            seasonHint = seasonHint,
            partHint = partHint,
            isFinalSeason = isFinalSeason,
            episodeHint = episodeHint,
            mediaFormHint = mediaFormHint,
            yearHint = yearHint,
            isSpecial = specialInfo != null,
            specialIndex = specialInfo?.index,
            episodeDecimalHint = episodeDecimalHint,
        )
    }

    private fun analyzeSiblingFiles(siblingFileNames: List<String>): SiblingFolderSummary {
        var regularCount = 0
        var minEp: Int? = null
        var maxEp: Int? = null
        val siblingCoreTitles = mutableListOf<String>()
        val siblingEpSet = LinkedHashSet<Int>()

        for (sib in siblingFileNames) {
            val trimmed = sib.trim()
            if (trimmed.isEmpty() || extraFileRegex.containsMatchIn(trimmed)) continue
            regularCount++
            val ep = EpisodeNumberExtractor.extractEpisode(trimmed)
            if (ep != null) {
                siblingEpSet += ep
                if (minEp == null || ep < minEp) minEp = ep
                if (maxEp == null || ep > maxEp) maxEp = ep
            }
            val sibCore = parseFileNameCore(trimmed).title
            if (sibCore.isNotEmpty()) siblingCoreTitles += sibCore
        }

        val distinctTitles = siblingCoreTitles.map(::normalizeForMatch).filter { it.isNotEmpty() }.distinct()
        var lowOverlapPairFound = false
        if (distinctTitles.size >= 2) {
            val first = siblingCoreTitles.first()
            for (other in siblingCoreTitles.drop(1)) {
                if (normalizeForMatch(other) == normalizeForMatch(first)) continue
                if (titleOverlapRatio(first, other) < 0.55) {
                    lowOverlapPairFound = true
                    break
                }
            }
        }
        val isHeterogeneousFolder = (lowOverlapPairFound && siblingEpSet.size < 3) ||
            (distinctTitles.size >= 2 && siblingEpSet.isEmpty())
        return SiblingFolderSummary(regularCount, minEp, maxEp, isHeterogeneousFolder)
    }

    private fun aggregateQueryCandidates(
        parsedFile: ParsedFileName,
        resolved: ResolvedSeasonAndEpisode,
    ): List<String> {
        val queries = LinkedHashSet<String>()
        fun addQuery(q: String?) {
            val t = q?.trim().orEmpty()
            if (t.isNotEmpty() && queries.size < 5) queries += t
        }

        val fileAliases = (generateTitleAliases(parsedFile.title) + parsedFile.extraTitles).distinct()
        val rootAliases = generateTitleAliases(resolved.seriesRoot)
        val rootPrimary = rootAliases.firstOrNull().orEmpty()
        val seasonHint = resolved.seasonHint
        val partHint = resolved.partHint

        when {
            resolved.mediaFormHint == MediaFormHint.MOVIE && fileAliases.isNotEmpty() -> {
                fileAliases.forEach(::addQuery)
                if (rootPrimary.isNotEmpty() && normalizeForMatch(rootPrimary) != normalizeForMatch(fileAliases.first())) {
                    if (!resolved.arcSubtitle.isNullOrBlank()) addQuery("$rootPrimary ${resolved.arcSubtitle}")
                    addQuery(MediaIdentityCjkLexicon.formatMovieQuery(rootPrimary))
                    addQuery(rootPrimary)
                }
            }
            rootPrimary.isNotEmpty() && !resolved.arcSubtitle.isNullOrBlank() -> {
                addQuery("$rootPrimary ${resolved.arcSubtitle}")
                if (resolved.isFinalSeason) {
                    addQuery(MediaIdentityCjkLexicon.formatFinalSeasonQuery(rootPrimary))
                } else if (seasonHint != null && seasonHint > 1) {
                    addQuery(MediaIdentityCjkLexicon.formatSeasonQuery(rootPrimary, seasonHint))
                }
                rootAliases.forEach(::addQuery)
                fileAliases.forEach(::addQuery)
            }
            rootPrimary.isNotEmpty() && (resolved.isFinalSeason || (seasonHint != null && seasonHint > 1) || (partHint != null && partHint > 1)) -> {
                if (resolved.isFinalSeason) addQuery(MediaIdentityCjkLexicon.formatFinalSeasonQuery(rootPrimary))
                if (seasonHint != null && seasonHint > 1 && partHint != null && partHint > 1) {
                    addQuery(MediaIdentityCjkLexicon.formatSeasonPartQuery(rootPrimary, seasonHint, partHint))
                }
                if (seasonHint != null && seasonHint > 1) {
                    addQuery(MediaIdentityCjkLexicon.formatSeasonQuery(rootPrimary, seasonHint))
                }
                if (partHint != null && partHint > 1 && (seasonHint == null || seasonHint <= 1)) {
                    addQuery("$rootPrimary Part $partHint")
                }
                rootAliases.forEach(::addQuery)
                fileAliases.forEach(::addQuery)
            }
            else -> {
                rootAliases.forEach(::addQuery)
                fileAliases.forEach(::addQuery)
            }
        }
        return queries.toList()
    }

    /** 从作品标题提取显式季数（含中/英/日季标、Unicode 与严格大写 ASCII 罗马数字 II/III/IV）。 */
    public fun extractExplicitSeason(title: String): Int? {
        val patterns = listOf(
            Regex("(?i)\\bseason\\s*[-_. ]*(\\d{1,2})\\b"),
            Regex("(?i)\\b(\\d{1,2})(?:st|nd|rd|th)\\s+season\\b"),
            Regex("(?i)(?:^|[\\s._-])s(\\d{1,2})(?:$|[\\s._-])"),
            Regex("第\\s*(\\d{1,2})\\s*[季期]"),
            Regex("(?:^|[\\s\\u4E00-\\u9FFF\\u3040-\\u30FF._-])(\\d{1,2})\\s*期"),
        )
        patterns.asSequence()
            .mapNotNull { pattern -> pattern.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            .firstOrNull { it > 0 }
            ?.let { return it }
        val chinese = Regex("第\\s*([一二三四五六七八九十两]{1,3})\\s*[季期]")
            .find(title)
            ?.groupValues
            ?.getOrNull(1)
        chinese?.let(MediaIdentityCjkLexicon::parseChineseSeasonNumber)?.let { return it }
        Regex("(?i)\\bs\\s*(\\d{1,2})\\b").find(title)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
            ?.let { return it }
        for (ch in title) {
            when (ch) {
                '\u2161' -> return 2
                '\u2162' -> return 3
                '\u2163' -> return 4
            }
        }
        val romanMatch = Regex("(?:^|[\\s._\\-:：/])(II|III|IV)(?:$|[\\s._\\-:：/\\[【(（])").find(title)
        if (romanMatch != null) {
            val before = title.substring(0, romanMatch.range.first)
            if (!Regex("(?i)(?:part|cour)[\\s._\\-:：/]*$").containsMatchIn(before)) {
                return when (romanMatch.groupValues[1]) {
                    "II" -> 2
                    "III" -> 3
                    "IV" -> 4
                    else -> null
                }
            }
        }
        return null
    }

    /** 将原始文件名清洗为简洁搜索关键词（去除媒体扩展名、括号标签、分辨率与集数尾缀）。 */
    public fun cleanSearchKeyword(fileName: String): String {
        var s = if (lastSegmentIsKnownCleanExtension(fileName)) fileName.substringBeforeLast('.') else fileName
        s = Regex("\\[[^\\]]*\\]").replace(s, " ")
        s = Regex("【[^】]*】").replace(s, " ")
        s = Regex("(?i)\\d{3,4}p|\\b4k\\b|\\b\\d{2,3}fps\\b").replace(s, " ")
        val epMarker = Regex("(?i)S\\d{1,2}\\s*E\\d{1,3}|(?i)\\bEP?\\s*\\d{1,3}\\b|第\\s*\\d{1,3}\\s*[话話集]|[-\\s]\\d{1,3}\\b")
        val cut = epMarker.find(s)?.range?.first ?: s.length
        s = s.substring(0, cut)
        s = s.replace(Regex("[-_·]"), " ").replace(Regex("\\s+"), " ").trim()
        return if (s.length > 40) s.take(40).trim() else s
    }

    private fun lastSegmentIsKnownCleanExtension(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex) return false
        return name.substring(dot + 1).lowercase() in CLEAN_KEYWORD_EXTENSIONS
    }

    private val CLEAN_KEYWORD_EXTENSIONS = setOf(
        "mkv", "mp4", "avi", "ts", "m2ts", "webm", "flv", "mov", "wmv", "rmvb", "rm", "m4v", "mpg", "mpeg", "3gp",
    )
}
