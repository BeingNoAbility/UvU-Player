package io.github.beingnoability.uvuplayer.danmaku.render

import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuConfig
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuMode

data class DanmakuPreprocessOptions(
    val hideScroll: Boolean = false,
    val hideTop: Boolean = false,
    val hideBottom: Boolean = false,
    val hideColored: Boolean = false,
    val mergeDuplicates: Boolean = true,
    val blockedKeywords: List<String> = emptyList(),
)

fun DanmakuConfig.toPreprocessOptions(): DanmakuPreprocessOptions = DanmakuPreprocessOptions(
    hideScroll = hideScroll,
    hideTop = hideTop,
    hideBottom = hideBottom,
    hideColored = hideColored,
    mergeDuplicates = mergeDuplicates,
    blockedKeywords = blockedKeywords,
)

/**
 * 确定性弹幕预处理器（由 `spec/fixtures/danmaku_preprocess.json` 黄金夹具守卫）：
 * 1. 按类型、彩色（colorRgb != 0xFFFFFF）与忽略大小写关键词过滤；
 * 2. 按 (mode, normalizedText) 分桶，在锚定 5 秒窗口内合并重复刷屏（输出 `原文 ×N`），
 *    仅折叠 `>= 3` 连续相同字符（保留 `100`≠`10`、`2022`≠`202`、`good`≠`god`）。
 */
object DanmakuPreprocessor {
    const val MERGE_WINDOW_SEC: Double = 5.0
    private const val WHITE_RGB: Int = 0xFFFFFF

    private data class BucketKey(
        val mode: DanmakuMode,
        val normalizedText: String,
    )

    private class MergeBucket(
        val firstTimeSec: Double,
        val outputIndex: Int,
        val representative: DanmakuEntry,
        var count: Int = 1,
    )

    fun normalizeForDedup(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val lowered = trimmed.lowercase()
        val out = StringBuilder(lowered.length)
        var prevCp = -1
        var runLen = 0
        var lastWasSpace = false
        var i = 0
        while (i < lowered.length) {
            val cp = lowered.codePointAt(i)
            val step = Character.charCount(cp)
            i += step
            if (Character.isWhitespace(cp)) {
                if (!lastWasSpace) {
                    out.append(' ')
                    prevCp = ' '.code
                    runLen = 1
                    lastWasSpace = true
                }
                continue
            }
            lastWasSpace = false
            if (cp == prevCp) {
                runLen++
                if (runLen <= 2) {
                    out.appendCodePoint(cp)
                }
            } else {
                prevCp = cp
                runLen = 1
                out.appendCodePoint(cp)
            }
        }
        return out.toString()
    }

    fun preprocess(
        entries: List<DanmakuEntry>,
        options: DanmakuPreprocessOptions,
    ): List<DanmakuEntry> {
        if (entries.isEmpty()) return emptyList()

        // 保证时间有序（已有序时零拷贝）
        var isSorted = true
        for (idx in 1 until entries.size) {
            if (entries[idx - 1].timeSec > entries[idx].timeSec) {
                isSorted = false
                break
            }
        }
        val ordered = if (isSorted) entries else entries.sortedBy { it.timeSec }

        val keywords = options.blockedKeywords
            .asSequence()
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()

        val filtered = ArrayList<DanmakuEntry>(ordered.size)
        for (entry in ordered) {
            if (entry.text.isBlank()) continue
            when (entry.mode) {
                DanmakuMode.SCROLL -> if (options.hideScroll) continue
                DanmakuMode.TOP -> if (options.hideTop) continue
                DanmakuMode.BOTTOM -> if (options.hideBottom) continue
                else -> continue
            }
            if (options.hideColored && (entry.color and WHITE_RGB) != WHITE_RGB) {
                continue
            }
            if (keywords.isNotEmpty()) {
                val lowerText = entry.text.lowercase()
                if (keywords.any { lowerText.contains(it) }) continue
            }
            filtered.add(entry)
        }

        if (!options.mergeDuplicates || filtered.size <= 1) {
            return filtered
        }

        val out = ArrayList<DanmakuEntry>(filtered.size)
        val buckets = HashMap<BucketKey, MergeBucket>(minOf(filtered.size, 1024))

        for (entry in filtered) {
            val norm = normalizeForDedup(entry.text)
            if (norm.isEmpty()) {
                out.add(entry)
                continue
            }
            val key = BucketKey(entry.mode, norm)
            val existing = buckets[key]
            // 锚定时间窗（以 bucket.firstTimeSec 为基准，严禁滑动窗口把 2 分钟 OP 压成 t=0 单条）
            if (existing != null && entry.timeSec - existing.firstTimeSec <= MERGE_WINDOW_SEC) {
                existing.count++
            } else {
                if (existing != null && existing.count > 1) {
                    val rep = existing.representative
                    out[existing.outputIndex] = rep.copy(text = "${rep.text.trim()} ×${existing.count}")
                }
                val idx = out.size
                out.add(entry)
                buckets[key] = MergeBucket(
                    firstTimeSec = entry.timeSec,
                    outputIndex = idx,
                    representative = entry,
                )
            }
        }

        for (bucket in buckets.values) {
            if (bucket.count > 1) {
                val rep = bucket.representative
                out[bucket.outputIndex] = rep.copy(text = "${rep.text.trim()} ×${bucket.count}")
            }
        }
        return out
    }
}
