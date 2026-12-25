package io.github.beingnoability.uvuplayer.ext.danmaku

public enum class DanmakuMode(public val code: Int) {
    SCROLL(1),
    BOTTOM(4),
    TOP(5),
    REVERSE(6),
    SPECIAL(7),
    ;

    public companion object {
        public fun fromCode(code: Int): DanmakuMode =
            entries.firstOrNull { it.code == code } ?: SCROLL
    }
}

/**
 * 平台无关弹幕条（`sourceId` 为开放字符串，如 `"local_file"` 或任意第三方源标识，彻底替代封闭枚举）。
 */
public data class DanmakuItem(
    val timeSec: Double,
    val mode: DanmakuMode,
    val colorRgb: Int,
    val text: String,
    val sourceId: String,
    val fontSize: Int? = null,
)

/** 弹幕显示与过滤数值范围单一真相源（供设置 UI、持久化校验与运行时引擎统一消费）。 */
public object DanmakuBounds {
    public const val OPACITY_MIN: Float = 0.2f
    public const val OPACITY_MAX: Float = 1.0f
    public const val FONT_SIZE_MIN: Float = 0f
    public const val FONT_SIZE_MAX: Float = 48f
    public const val DISPLAY_AREA_MIN: Float = 0.25f
    public const val DISPLAY_AREA_MAX: Float = 1.0f
    public const val SPEED_MIN: Float = 0.5f
    public const val SPEED_MAX: Float = 2.0f
    public const val STROKE_MIN: Float = 0f
    public const val STROKE_MAX: Float = 5f
    public const val MAX_ON_SCREEN_MIN: Int = 0
    public const val MAX_ON_SCREEN_MAX: Int = 120
    public const val TIME_OFFSET_MIN: Double = -60.0
    public const val TIME_OFFSET_MAX: Double = 60.0
    public const val MAX_BLOCKED_KEYWORDS: Int = 64
}

public data class DanmakuConfig(
    val enabled: Boolean = true,
    val opacity: Float = 1.0f,
    val fontSize: Float = 0f,
    val displayArea: Float = 0.75f,
    val speedMultiplier: Float = 1.0f,
    val strokeWidth: Float = 2.0f,
    val hideScroll: Boolean = false,
    val hideTop: Boolean = false,
    val hideBottom: Boolean = false,
    val hideColored: Boolean = false,
    val mergeDuplicates: Boolean = true,
    val bold: Boolean = false,
    val blockedKeywords: List<String> = emptyList(),
    val timeOffsetSec: Double = 0.0,
    val maxOnScreen: Int = 0,
) {
    public fun clamped(): DanmakuConfig = copy(
        opacity = opacity.takeIf { it.isFinite() }?.coerceIn(DanmakuBounds.OPACITY_MIN, DanmakuBounds.OPACITY_MAX) ?: 1.0f,
        fontSize = fontSize.takeIf { it.isFinite() }?.coerceIn(DanmakuBounds.FONT_SIZE_MIN, DanmakuBounds.FONT_SIZE_MAX) ?: 0f,
        displayArea = displayArea.takeIf { it.isFinite() }?.coerceIn(DanmakuBounds.DISPLAY_AREA_MIN, DanmakuBounds.DISPLAY_AREA_MAX) ?: 0.75f,
        speedMultiplier = speedMultiplier.takeIf { it.isFinite() }?.coerceIn(DanmakuBounds.SPEED_MIN, DanmakuBounds.SPEED_MAX) ?: 1.0f,
        strokeWidth = strokeWidth.takeIf { it.isFinite() }?.coerceIn(DanmakuBounds.STROKE_MIN, DanmakuBounds.STROKE_MAX) ?: 2.0f,
        timeOffsetSec = timeOffsetSec.takeIf { it.isFinite() }?.coerceIn(DanmakuBounds.TIME_OFFSET_MIN, DanmakuBounds.TIME_OFFSET_MAX) ?: 0.0,
        maxOnScreen = maxOnScreen.coerceIn(DanmakuBounds.MAX_ON_SCREEN_MIN, DanmakuBounds.MAX_ON_SCREEN_MAX),
    )
}

public data class DanmakuPreprocessOptions(
    val hideScroll: Boolean = false,
    val hideTop: Boolean = false,
    val hideBottom: Boolean = false,
    val hideColored: Boolean = false,
    val mergeDuplicates: Boolean = true,
    val blockedKeywords: List<String> = emptyList(),
)

public fun DanmakuConfig.toPreprocessOptions(): DanmakuPreprocessOptions = DanmakuPreprocessOptions(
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
public object DanmakuPreprocessor {
    public const val MERGE_WINDOW_SEC: Double = 5.0
    private const val WHITE_RGB: Int = 0xFFFFFF

    private data class BucketKey(
        val mode: DanmakuMode,
        val normalizedText: String,
    )

    private class MergeBucket(
        val firstTimeSec: Double,
        val outputIndex: Int,
        val representative: DanmakuItem,
        var count: Int = 1,
    )

    public fun normalizeForDedup(text: String): String {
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

    public fun preprocess(
        entries: List<DanmakuItem>,
        options: DanmakuPreprocessOptions,
    ): List<DanmakuItem> {
        if (entries.isEmpty()) return emptyList()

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

        val filtered = ArrayList<DanmakuItem>(ordered.size)
        for (entry in ordered) {
            if (entry.text.isBlank()) continue
            when (entry.mode) {
                DanmakuMode.SCROLL -> if (options.hideScroll) continue
                DanmakuMode.TOP -> if (options.hideTop) continue
                DanmakuMode.BOTTOM -> if (options.hideBottom) continue
                else -> continue
            }
            if (options.hideColored && (entry.colorRgb and WHITE_RGB) != WHITE_RGB) {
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

        val out = ArrayList<DanmakuItem>(filtered.size)
        val buckets = HashMap<BucketKey, MergeBucket>(minOf(filtered.size, 1024))

        for (entry in filtered) {
            val norm = normalizeForDedup(entry.text)
            if (norm.isEmpty()) {
                out.add(entry)
                continue
            }
            val key = BucketKey(entry.mode, norm)
            val existing = buckets[key]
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

public class ScrollLaneAllocator(private val laneCount: Int) {
    private val enterTime = DoubleArray(laneCount) { Double.NEGATIVE_INFINITY }
    private val lastWidth = FloatArray(laneCount)

    public fun allocate(timeSec: Double, width: Float, speed: Float): Int {
        val lane = findAvailableLane(timeSec, speed)
        if (lane >= 0) occupy(lane, timeSec, width)
        return lane
    }

    public fun findAvailableLane(timeSec: Double, speed: Float): Int {
        for (lane in 0 until laneCount) {
            val prev = enterTime[lane]
            if (prev.isInfinite() || (timeSec - prev) * speed >= lastWidth[lane]) {
                return lane
            }
        }
        return -1
    }

    public fun occupy(lane: Int, timeSec: Double, width: Float) {
        require(lane in 0 until laneCount) { "Scroll danmaku lane out of range: $lane" }
        enterTime[lane] = timeSec
        lastWidth[lane] = width
    }

    public fun reset() {
        enterTime.fill(Double.NEGATIVE_INFINITY)
        lastWidth.fill(0f)
    }
}

public class FixedLaneAllocator(private val laneCount: Int) {
    private val occupiedUntil = DoubleArray(laneCount) { Double.NEGATIVE_INFINITY }

    public fun allocate(timeSec: Double, durationSec: Double): Int {
        val lane = findAvailableLane(timeSec)
        if (lane >= 0) occupy(lane, timeSec, durationSec)
        return lane
    }

    public fun findAvailableLane(timeSec: Double): Int {
        for (lane in 0 until laneCount) {
            if (occupiedUntil[lane] <= timeSec) {
                return lane
            }
        }
        return -1
    }

    public fun occupy(lane: Int, timeSec: Double, durationSec: Double) {
        require(lane in 0 until laneCount) { "Fixed danmaku lane out of range: $lane" }
        occupiedUntil[lane] = timeSec + durationSec
    }

    public fun reset() {
        occupiedUntil.fill(Double.NEGATIVE_INFINITY)
    }
}
