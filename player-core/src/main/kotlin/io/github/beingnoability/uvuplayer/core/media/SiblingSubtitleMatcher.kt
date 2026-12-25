package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.core.text.PlayerCjkLexicon

/**
 * 同目录字幕的纯匹配与排序算法。
 *
 * 不负责目录访问或文件下载，Android/桌面平台只需把列目录结果交给本对象，
 * 即可保持严格同名、中文语言偏好与字幕后缀优先级一致。
 */
object SiblingSubtitleMatcher {
    /** 支持的字幕后缀，顺序同时表示同级候选的优先级（文本字幕优先于超大蓝光 PGS .sup 与 VobSub .idx）。 */
    val extensions: List<String> = listOf("ass", "ssa", "srt", "vtt", "sup", "idx", "sub")

    /** 若存在 `.idx`，则过滤掉同 stem 的裸 `.sub`（VobSub `.sub` 作为 `.idx` 的伴随二进制数据文件加载，不单独展示）。 */
    fun filterPairedVobsubEntries(entries: List<MediaEntry>): List<MediaEntry> {
        val idxStems = entries.asSequence()
            .filter { !it.isDirectory && it.name.substringAfterLast('.', "").equals("idx", ignoreCase = true) }
            .map { it.name.substringBeforeLast('.').lowercase() }
            .toSet()
        if (idxStems.isEmpty()) return entries
        return entries.filterNot { entry ->
            !entry.isDirectory &&
                entry.name.substringAfterLast('.', "").equals("sub", ignoreCase = true) &&
                entry.name.substringBeforeLast('.').lowercase() in idxStems
        }
    }

    /** 查找与指定 `.idx` 文件同 stem 的伴随 `.sub` 条目。 */
    fun findCompanionSubEntry(entries: List<MediaEntry>, idxFileName: String): MediaEntry? {
        if (!idxFileName.substringAfterLast('.', "").equals("idx", ignoreCase = true)) return null
        val targetSubName = idxFileName.substringBeforeLast('.') + ".sub"
        return entries.firstOrNull { !it.isDirectory && it.name.equals(targetSubName, ignoreCase = true) }
    }

    private val scLangs = setOf(
        "zc", "sc", "chs", "zh-hans", "zh-hans-cn", "zh-cn", "zh_cn", "gb",
        "scjp", "chsjp", "chs&jp", "chs_jp", "simplified",
    ) + PlayerCjkLexicon.SIBLING_SUBTITLE_SC_CJK_TAGS
    private val tcLangs = setOf(
        "tc", "cht", "zh-hant", "zh-hant-tw", "zh-tw", "zh_tw", "zh-hk", "big5", "zh",
        "tcjp", "chtjp", "cht&jp", "cht_jp", "traditional",
    ) + PlayerCjkLexicon.SIBLING_SUBTITLE_TC_CJK_TAGS

    /**
     * 选出可自动加载的同名字幕并排序。
     *
     * preference=sc/tc 时：偏好语言 > 另一中文 > 严格同名；none/未知值只接受严格同名。
     * 同一语言级别内按 [extensions]，最后按小写文件名稳定排序。
     */
    fun automaticCandidates(
        entries: List<MediaEntry>,
        videoTitle: String,
        preference: String,
    ): List<MediaEntry> {
        val baseName = videoTitle.substringBeforeLast('.').trim()
        if (baseName.isEmpty()) return emptyList()
        val normalizedPreference = preference.lowercase().takeIf { it == "sc" || it == "tc" } ?: "none"

        val filtered = filterPairedVobsubEntries(entries)
        return filtered.asSequence()
            .filterNot { it.isDirectory }
            .mapNotNull { entry ->
                val language = matchLanguage(entry.name, baseName, normalizedPreference) ?: return@mapNotNull null
                RankedEntry(
                    entry = entry,
                    languageOrder = languageOrder(language, normalizedPreference),
                    extensionOrder = extensions.indexOf(entry.name.substringAfterLast('.', "").lowercase()),
                )
            }
            .sortedWith(
                compareBy<RankedEntry> { it.languageOrder }
                    .thenBy { it.extensionOrder }
                    .thenBy { it.entry.name.lowercase() },
            )
            .map { it.entry }
            .toList()
    }

    /** 列出全部字幕文件（不限同名），排除目录与已成对的 VobSub 裸 `.sub`，按小写文件名稳定排序。 */
    fun allSubtitles(entries: List<MediaEntry>): List<MediaEntry> = filterPairedVobsubEntries(entries).asSequence()
        .filter { !it.isDirectory && it.name.substringAfterLast('.', "").lowercase() in extensions }
        .sortedBy { it.name.lowercase() }
        .toList()

    private fun matchLanguage(name: String, baseName: String, preference: String): String? {
        val extension = name.substringAfterLast('.', "").lowercase()
        if (extension !in extensions) return null
        val stem = name.substringBeforeLast('.').trim()
        if (stem.equals(baseName, ignoreCase = true)) return "none"
        if (preference == "none") return null

        val languageSegment = stem.substringAfterLast('.').lowercase()
        val candidateBaseName = stem.substringBeforeLast('.')
        if (!candidateBaseName.equals(baseName, ignoreCase = true)) return null
        return when (languageSegment) {
            in scLangs -> "sc"
            in tcLangs -> "tc"
            else -> null
        }
    }

    private fun languageOrder(language: String, preference: String): Int = when {
        preference == "none" -> 0
        language == preference -> 0
        language == "none" -> 2
        else -> 1
    }

    private data class RankedEntry(
        val entry: MediaEntry,
        val languageOrder: Int,
        val extensionOrder: Int,
    )
}
