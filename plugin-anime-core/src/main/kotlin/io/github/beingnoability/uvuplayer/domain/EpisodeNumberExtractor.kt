package io.github.beingnoability.uvuplayer.domain

object EpisodeNumberExtractor {
    private val mediaExtensions = setOf(
        "mkv", "mp4", "avi", "ts", "m2ts", "mts", "webm", "flv",
        "mov", "wmv", "rmvb", "rm", "m4v", "mpg", "mpeg", "vob", "ogm", "3gp",
    )
    private val resolutionValues = setOf(480, 576, 720, 1080, 1440, 2160, 4320)

    private val sxxexx = Regex("(?i)S(\\d{1,2})\\s*E(\\d{1,3})")
    private val seasonSpaceEp = Regex("(?i)\\bS(\\d{1,2})[\\s._-]+(\\d{1,3})(?:v\\d+)?(?![A-Za-z\\d])")
    private val cjkDi = Regex("第\\s*(\\d{1,3})\\s*[话話集]")
    private val epMarker = Regex("(?i)\\bEP?\\s*(\\d{1,3})(?:v\\d+)?(?![A-Za-z\\d])")
    private val bracketRangeOrSingle = Regex("[\\[【]\\s*(\\d{1,3})(?:\\s*[-~]\\s*\\d{1,3})?(?:v\\d+)?\\s*[\\]】]")
    private val delimNum = Regex("[\\-_]\\s*(\\d{1,3})(?:v\\d+)?\\s*(?![A-Za-z\\d])")
    private val bareNumeric = Regex("^\\s*(\\d{1,4})(?:v\\d+)?\\s*$")
    private val leadingGroup = Regex("^\\s*(?:\\[[^\\]]+\\]|【[^】]+】)\\s*")
    private val leadingNumAfterGroup = Regex("^(\\d{2,3})(?:v\\d+)?(?=[\\s\\-_\\u4E00-\\u9FFF\\u3040-\\u30FF\\uAC00-\\uD7AF])")
    private val leadingZeroPaddedSpaced = Regex("^(0\\d{1,2})(?:v\\d+)?(?:\\s+|\\s*[-_]\\s*)(?![\\dpP])")
    private val leadingNumSpaceCjk = Regex("^(\\d{1,3})(?:v\\d+)?\\s+(?=[\\u4E00-\\u9FFF\\u3040-\\u30FF\\uAC00-\\uD7AF])")
    private val spaceNumBeforeBracket = Regex("(?<=\\s)(\\d{1,3})(?:v\\d+)?(?=\\s*[\\[【(（])")
    private val trailingPaddedNum = Regex("(?<=\\s)(\\d{2,3})(?:v\\d+)?\\s*$")
    private val nonEpisodePrefixWords = Regex("(?i)(?:part|vol\\.?|season|movie|film|no\\.?|ver\\.?|disc|cd|h\\.?|x)\\s*$")

    private fun stripKnownMediaExtension(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex) return name
        val ext = name.substring(dot + 1).lowercase()
        return if (ext in mediaExtensions) name.substring(0, dot) else name
    }

    private fun isValidEpisode(n: Int?, rejectResolutions: Boolean = false): Boolean {
        if (n == null || n <= 0) return false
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

    fun extractEpisode(name: String): Int? {
        sxxexx.find(name)?.let { m ->
            val n = m.groupValues.getOrNull(2)?.toIntOrNull()
            if (isValidEpisode(n)) return n
        }
        seasonSpaceEp.find(name)?.let { m ->
            val n = m.groupValues.getOrNull(2)?.toIntOrNull()
            if (isValidEpisode(n, rejectResolutions = true)) return n
        }
        cjkDi.find(name)?.let { m ->
            val n = m.groupValues.getOrNull(1)?.toIntOrNull()
            if (isValidEpisode(n)) return n
        }
        epMarker.find(name)?.let { m ->
            val n = m.groupValues.getOrNull(1)?.toIntOrNull()
            if (isValidEpisode(n)) return n
        }
        for (m in bracketRangeOrSingle.findAll(name)) {
            val n = m.groupValues.getOrNull(1)?.toIntOrNull()
            if (isValidEpisode(n, rejectResolutions = true)) return n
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
