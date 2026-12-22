package io.github.beingnoability.uvuplayer.ext.identity

data class SpecialEpisodeInfo(
    val kind: String,
    val index: Int,
)

object EpisodeNumberExtractor {
    private val mediaExtensions = setOf(
        "mkv", "mp4", "avi", "ts", "m2ts", "mts", "webm", "flv",
        "mov", "wmv", "rmvb", "rm", "m4v", "mpg", "mpeg", "vob", "ogm", "3gp",
    )
    private val resolutionValues = setOf(480, 576, 720, 1080, 1440, 2160, 4320)

    private val s00Exx = Regex("(?i)\\bS00\\s*E0*(\\d{1,3})(?:v\\d+)?(?![A-Za-z\\d]|\\.\\d)")
    private val specialTagNum = Regex("(?i)(?:^|[\\s.\\-_\\[【(（])(SP|OVA|OAD)\\s*0*(\\d{1,3})(?:v\\d+)?(?=$|[\\s.\\-_\\]】)）])")
    private val cjkSpecialNum = Regex("(?:特别篇|特別篇|番外篇?)\\s*0*(\\d{1,2})(?![\\d]|\\.\\d)")

    private val fracSxxExx = Regex("(?i)S0*([1-9]\\d?)\\s*E(\\d{1,3}\\.5)(?:v\\d+)?(?![A-Za-z\\d])")
    private val fracCjkDi = Regex("第\\s*(\\d{1,3}\\.5)\\s*[话話集]")
    private val fracEpMarker = Regex("(?i)\\bEP?\\s*(\\d{1,3}\\.5)(?:v\\d+)?(?![A-Za-z\\d])")
    private val fracBracket = Regex("[\\[【]\\s*(\\d{1,3}\\.5)(?:v\\d+)?\\s*[\\]】]")
    private val fracDelim = Regex("[\\-_]\\s*(\\d{1,3}\\.5)(?:v\\d+)?\\s*(?![A-Za-z\\d\\u4E00-\\u9FFF])")
    private val fracBare = Regex("^\\s*(\\d{1,3}\\.5)(?:v\\d+)?\\s*$")
    private val fracSpaceBeforeBracket = Regex("(?<=\\s)(\\d{1,3}\\.5)(?:v\\d+)?(?=\\s*[\\[【(（])")

    private val sxxexx = Regex("(?i)S(\\d{1,2})\\s*E(\\d{1,3})(?!\\.\\d)")
    private val seasonSpaceEp = Regex("(?i)\\bS(\\d{1,2})[\\s._-]+(\\d{1,3})(?:v\\d+)?(?![A-Za-z\\d]|\\.\\d)")
    private val cjkDi = Regex("第\\s*(\\d{1,3})\\s*[话話集]")
    private val epMarker = Regex("(?i)\\bEP?\\s*(\\d{1,3})(?:v\\d+)?(?![A-Za-z\\d]|\\.\\d)")
    private val bracketRangeOrSingle = Regex("[\\[【]\\s*(\\d{1,3})(?:\\s*[-~]\\s*\\d{1,3})?(?:v\\d+)?\\s*[\\]】]")
    private val delimNum = Regex("[\\-_]\\s*(\\d{1,3})(?:v\\d+)?\\s*(?![A-Za-z\\d]|\\.\\d)")
    private val bareNumeric = Regex("^\\s*(\\d{1,4})(?:v\\d+)?\\s*$")
    private val leadingGroup = Regex("^\\s*(?:\\[[^\\]]+\\]|【[^】]+】)\\s*")
    private val leadingNumAfterGroup = Regex("^(\\d{2,3})(?:v\\d+)?(?=[\\s\\-_\\u4E00-\\u9FFF\\u3040-\\u30FF\\uAC00-\\uD7AF])")
    private val leadingZeroPaddedSpaced = Regex("^(0\\d{1,2})(?:v\\d+)?(?:\\s+|\\s*[-_]\\s*)(?![\\dpP])")
    private val leadingNumSpaceCjk = Regex("^(\\d{1,3})(?:v\\d+)?\\s+(?=[\\u4E00-\\u9FFF\\u3040-\\u30FF\\uAC00-\\uD7AF])")
    private val spaceNumBeforeBracket = Regex("(?<=\\s)(\\d{1,3})(?:v\\d+)?(?=\\s*[\\[【(（])")
    private val trailingPaddedNum = Regex("(?<=\\s)(\\d{2,3})(?:v\\d+)?\\s*$")
    private val nonEpisodePrefixWords = Regex("(?i)(?:part|cour|vol\\.?|season|movie|film|no\\.?|ver\\.?|disc|cd|h\\.?|x)\\s*$")

    private fun stripKnownMediaExtension(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex) return name
        val ext = name.substring(dot + 1).lowercase()
        return if (ext in mediaExtensions) name.substring(0, dot) else name
    }

    private fun isValidEpisode(n: Int?, rejectResolutions: Boolean = false, allowZero: Boolean = false): Boolean {
        if (n == null) return false
        if (allowZero) {
            if (n < 0) return false
        } else {
            if (n <= 0) return false
        }
        if (n in 1900..2099) return false
        if (rejectResolutions && n in resolutionValues) return false
        return true
    }

    private fun hasNonEpisodePrefix(text: String, matchStart: Int): Boolean {
        if (matchStart <= 0) return false
        val before = text.substring(0, matchStart)
        if (before.endsWith("第") || before.endsWith(".")) return true
        return nonEpisodePrefixWords.containsMatchIn(before)
    }

    /** 提取显式特典/特殊集信息（S00E02 / SP02 / OVA02 / OAD01 / 特别篇2）。命中后正片 episodeHint 必须为 null。 */
    fun extractSpecialInfo(name: String): SpecialEpisodeInfo? {
        val stem = stripKnownMediaExtension(name)
        s00Exx.find(stem)?.let { m ->
            val idx = m.groupValues.getOrNull(1)?.toIntOrNull()
            if (idx != null && idx > 0) return SpecialEpisodeInfo(kind = "S", index = idx)
        }
        specialTagNum.find(stem)?.let { m ->
            val kind = m.groupValues.getOrNull(1)?.uppercase().orEmpty()
            val idx = m.groupValues.getOrNull(2)?.toIntOrNull()
            if (kind.isNotEmpty() && idx != null && idx > 0) return SpecialEpisodeInfo(kind = kind, index = idx)
        }
        cjkSpecialNum.find(stem)?.let { m ->
            val idx = m.groupValues.getOrNull(1)?.toIntOrNull()
            if (idx != null && idx > 0) return SpecialEpisodeInfo(kind = "SP", index = idx)
        }
        return null
    }

    /** 优先提取 .5 半集总集篇（如 Ep12.5 / 第12.5话 / [12.5] / S01E12.5），严禁误伤 2.5次元的诱惑 或 5.1 声道。 */
    fun extractFractionalEpisode(name: String): Double? {
        val stem = stripKnownMediaExtension(name).trim()
        val candidates = sequenceOf(
            fracSxxExx.find(name)?.groupValues?.getOrNull(2),
            fracCjkDi.find(name)?.groupValues?.getOrNull(1),
            fracEpMarker.find(name)?.groupValues?.getOrNull(1),
            fracBracket.find(name)?.groupValues?.getOrNull(1),
            fracDelim.find(name)?.groupValues?.getOrNull(1),
            fracBare.matchEntire(stem)?.groupValues?.getOrNull(1),
        )
        for (raw in candidates) {
            val d = raw?.toDoubleOrNull()
            if (d != null && d >= 0.5 && d < 1900.0) return d
        }
        for (m in fracSpaceBeforeBracket.findAll(stem)) {
            if (hasNonEpisodePrefix(stem, m.range.first)) continue
            val d = m.groupValues.getOrNull(1)?.toDoubleOrNull()
            if (d != null && d >= 0.5 && d < 1900.0) return d
        }
        return null
    }

    fun extractEpisode(name: String): Int? {
        if (extractSpecialInfo(name) != null) return null
        if (extractFractionalEpisode(name) != null) return null

        sxxexx.find(name)?.let { m ->
            val season = m.groupValues.getOrNull(1)?.toIntOrNull()
            val n = m.groupValues.getOrNull(2)?.toIntOrNull()
            if (season != null && season > 0 && isValidEpisode(n, allowZero = true)) return n
        }
        seasonSpaceEp.find(name)?.let { m ->
            val n = m.groupValues.getOrNull(2)?.toIntOrNull()
            if (isValidEpisode(n, rejectResolutions = true)) return n
        }
        cjkDi.find(name)?.let { m ->
            val n = m.groupValues.getOrNull(1)?.toIntOrNull()
            if (isValidEpisode(n, allowZero = true)) return n
        }
        epMarker.find(name)?.let { m ->
            val n = m.groupValues.getOrNull(1)?.toIntOrNull()
            if (isValidEpisode(n, allowZero = true)) return n
        }
        for (m in bracketRangeOrSingle.findAll(name)) {
            val n = m.groupValues.getOrNull(1)?.toIntOrNull()
            if (isValidEpisode(n, rejectResolutions = true, allowZero = true)) return n
        }
        for (m in delimNum.findAll(name)) {
            val n = m.groupValues.getOrNull(1)?.toIntOrNull()
            if (isValidEpisode(n, rejectResolutions = true)) return n
        }

        val stem = stripKnownMediaExtension(name).trim()
        if (stem.isEmpty()) return null

        bareNumeric.matchEntire(stem)?.let { m ->
            val n = m.groupValues.getOrNull(1)?.toIntOrNull()
            if (isValidEpisode(n, rejectResolutions = true)) return n
        }

        val groupMatch = leadingGroup.find(stem)
        if (groupMatch != null) {
            val afterGroup = stem.substring(groupMatch.range.last + 1)
            if (afterGroup.isNotEmpty()) {
                leadingNumAfterGroup.find(afterGroup)?.let { m ->
                    val n = m.groupValues.getOrNull(1)?.toIntOrNull()
                    if (isValidEpisode(n, rejectResolutions = true)) return n
                }
            }
        }

        leadingZeroPaddedSpaced.find(stem)?.let { m ->
            val n = m.groupValues.getOrNull(1)?.toIntOrNull()
            if (isValidEpisode(n, rejectResolutions = true)) return n
        }

        leadingNumSpaceCjk.find(stem)?.let { m ->
            val n = m.groupValues.getOrNull(1)?.toIntOrNull()
            if (isValidEpisode(n, rejectResolutions = true)) return n
        }

        for (m in spaceNumBeforeBracket.findAll(stem)) {
            if (hasNonEpisodePrefix(stem, m.range.first)) continue
            val n = m.groupValues.getOrNull(1)?.toIntOrNull()
            if (isValidEpisode(n, rejectResolutions = true)) return n
        }

        trailingPaddedNum.find(stem)?.let { m ->
            if (!hasNonEpisodePrefix(stem, m.range.first)) {
                val n = m.groupValues.getOrNull(1)?.toIntOrNull()
                if (isValidEpisode(n, rejectResolutions = true)) return n
            }
        }

        return null
    }

    fun extractSeason(name: String): Int? {
        sxxexx.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { if (it > 0) return it }
        fracSxxExx.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { if (it > 0) return it }
        seasonSpaceEp.find(name)?.let { m ->
            val s = m.groupValues.getOrNull(1)?.toIntOrNull()
            val ep = m.groupValues.getOrNull(2)?.toIntOrNull()
            if (s != null && s > 0 && isValidEpisode(ep, rejectResolutions = true)) return s
        }
        return null
    }

    fun formatSxxExx(name: String): String? =
        sxxexx.find(name)?.let { "S${it.groupValues[1]}E${it.groupValues[2]}" }
}
