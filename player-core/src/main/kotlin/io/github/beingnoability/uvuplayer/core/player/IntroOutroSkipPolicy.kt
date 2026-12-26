package io.github.beingnoability.uvuplayer.core.player

import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefBounds
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefs

enum class SkipSegmentKind {
    INTRO,
    OUTRO,
    RECAP,
    PREVIEW,
}

data class SkipSegment(
    val id: String,
    val kind: SkipSegmentKind,
    val startMs: Long,
    val endMs: Long,
    val isManual: Boolean,
)

data class SkipEvaluationContext(
    val positionMs: Long,
    val segments: List<SkipSegment>,
    val autoSkipIntro: Boolean,
    val autoSkipOutro: Boolean,
    val isPlaying: Boolean,
    val isSeeking: Boolean,
    val resumeReady: Boolean,
    val abLoopActive: Boolean,
    val isUserScrubbing: Boolean,
)

data class SkipEvaluation(
    val activePillSegment: SkipSegment? = null,
    val autoSkipTarget: SkipSegment? = null,
)

/**
 * 纯 JVM 片头/片尾/前情/预告识别策略：
 * - 优先级：目录手动秒数 > 章节语义匹配（手动 INTRO/OUTRO 覆盖同类型章节匹配）；
 * - 严格按时间窗与片段时长约束过滤误匹配。
 */
object IntroOutroSkipPolicy {

    private const val MAX_INTRO_START_MS = 600_000L
    private const val MIN_INTRO_LENGTH_MS = 15_000L
    private const val MAX_INTRO_LENGTH_MS = 240_000L
    private const val MIN_OUTRO_LENGTH_MS = 15_000L
    private const val MAX_OUTRO_LENGTH_MS = 300_000L
    private const val MIN_RECAP_LENGTH_MS = 10_000L
    private const val MAX_RECAP_LENGTH_MS = 300_000L
    private const val MIN_PREVIEW_LENGTH_MS = 5_000L
    private const val MAX_PREVIEW_LENGTH_MS = 240_000L

    private val INTRO_TITLE_REGEX = Regex(
        "(?i)(?:^|[^a-z])(op|opening|intro)(?:$|[^a-z])|片头|主题歌|主題歌|op主题曲",
    )
    private val OUTRO_TITLE_REGEX = Regex(
        "(?i)(?:^|[^a-z])(ed|ending|outro|credits)(?:$|[^a-z])|片尾|ed主题曲",
    )
    private val RECAP_TITLE_REGEX = Regex(
        "(?i)(?:^|[^a-z])recap(?:$|[^a-z])|前情提要|前回",
    )
    private val PREVIEW_TITLE_REGEX = Regex(
        "(?i)(?:^|[^a-z])(preview|next\\s+episode)(?:$|[^a-z])|下集预告|予告",
    )

    fun resolveSkipSegments(
        chapters: List<ChapterInfo>,
        durationMs: Long,
        folderPrefs: FolderPlaybackPrefs?,
    ): List<SkipSegment> {
        if (durationMs <= 0L) return emptyList()
        val halfDurationMs = (durationMs * 0.5).toLong()
        val result = ArrayList<SkipSegment>(4)

        val manualIntroSec = folderPrefs?.introSkipSec?.takeIf {
            it in FolderPlaybackPrefBounds.MIN_SKIP_SEC..FolderPlaybackPrefBounds.MAX_SKIP_SEC
        }
        val manualIntroEndMs = manualIntroSec?.let { it.toLong() * 1_000L }
            ?.takeIf { it > 0L && it < halfDurationMs }
        if (manualIntroEndMs != null) {
            result.add(
                SkipSegment(
                    id = "manual:intro:$manualIntroEndMs",
                    kind = SkipSegmentKind.INTRO,
                    startMs = 0L,
                    endMs = manualIntroEndMs,
                    isManual = true,
                ),
            )
        }

        val manualOutroSec = folderPrefs?.outroSkipSec?.takeIf {
            it in FolderPlaybackPrefBounds.MIN_SKIP_SEC..FolderPlaybackPrefBounds.MAX_SKIP_SEC
        }
        val manualOutroStartMs = manualOutroSec?.let { durationMs - it.toLong() * 1_000L }
            ?.takeIf { it > halfDurationMs && it < durationMs }
        if (manualOutroStartMs != null) {
            result.add(
                SkipSegment(
                    id = "manual:outro:$manualOutroStartMs",
                    kind = SkipSegmentKind.OUTRO,
                    startMs = manualOutroStartMs,
                    endMs = durationMs,
                    isManual = true,
                ),
            )
        }

        val hasManualIntro = manualIntroEndMs != null
        val hasManualOutro = manualOutroStartMs != null
        val sortedChapters = chapters
            .filter { it.timeMs in 0L until durationMs }
            .sortedBy { it.timeMs }
        val maxIntroStartMs = minOf((durationMs * 0.35).toLong(), MAX_INTRO_START_MS)
        val minOutroStartMs = (durationMs * 0.65).toLong()

        for (i in sortedChapters.indices) {
            val ch = sortedChapters[i]
            val startMs = ch.timeMs
            val endMs = sortedChapters.getOrNull(i + 1)?.timeMs?.coerceAtMost(durationMs) ?: durationMs
            val lengthMs = endMs - startMs
            if (lengthMs <= 0L) continue

            val title = ch.title.trim()
            if (title.isEmpty()) continue
            val segment = matchChapterSegment(
                title = title,
                startMs = startMs,
                endMs = endMs,
                lengthMs = lengthMs,
                maxIntroStartMs = maxIntroStartMs,
                minOutroStartMs = minOutroStartMs,
                hasManualIntro = hasManualIntro,
                hasManualOutro = hasManualOutro,
            )
            if (segment != null) result.add(segment)
        }

        return result.sortedBy { it.startMs }
    }

    private fun matchChapterSegment(
        title: String,
        startMs: Long,
        endMs: Long,
        lengthMs: Long,
        maxIntroStartMs: Long,
        minOutroStartMs: Long,
        hasManualIntro: Boolean,
        hasManualOutro: Boolean,
    ): SkipSegment? = when {
        INTRO_TITLE_REGEX.containsMatchIn(title) -> {
            if (!hasManualIntro && startMs <= maxIntroStartMs && lengthMs in MIN_INTRO_LENGTH_MS..MAX_INTRO_LENGTH_MS) {
                SkipSegment("chapter:intro:$startMs:$endMs", SkipSegmentKind.INTRO, startMs, endMs, isManual = false)
            } else {
                null
            }
        }
        OUTRO_TITLE_REGEX.containsMatchIn(title) -> {
            if (!hasManualOutro && startMs >= minOutroStartMs && lengthMs in MIN_OUTRO_LENGTH_MS..MAX_OUTRO_LENGTH_MS) {
                SkipSegment("chapter:outro:$startMs:$endMs", SkipSegmentKind.OUTRO, startMs, endMs, isManual = false)
            } else {
                null
            }
        }
        RECAP_TITLE_REGEX.containsMatchIn(title) -> {
            if (startMs <= maxIntroStartMs && lengthMs in MIN_RECAP_LENGTH_MS..MAX_RECAP_LENGTH_MS) {
                SkipSegment("chapter:recap:$startMs:$endMs", SkipSegmentKind.RECAP, startMs, endMs, isManual = false)
            } else {
                null
            }
        }
        PREVIEW_TITLE_REGEX.containsMatchIn(title) -> {
            if (startMs >= minOutroStartMs && lengthMs in MIN_PREVIEW_LENGTH_MS..MAX_PREVIEW_LENGTH_MS) {
                SkipSegment("chapter:preview:$startMs:$endMs", SkipSegmentKind.PREVIEW, startMs, endMs, isManual = false)
            } else {
                null
            }
        }
        else -> null
    }
}

/**
 * 按 `(loadId, segmentId)` 维护自动跳过 / 手动跳过 / 忽略边沿闩锁，彻底杜绝用户回拖重看片头时的二次强跳死循环。
 */
class SkipSegmentStateMachine {
    private var loadId: Long = -1L
    private val autoSkippedIds = HashSet<String>()
    private val dismissedIds = HashSet<String>()
    private val manualSkippedIds = HashSet<String>()

    fun reset(loadId: Long) {
        if (this.loadId == loadId) return
        this.loadId = loadId
        autoSkippedIds.clear()
        dismissedIds.clear()
        manualSkippedIds.clear()
    }

    fun clearAllLatches() {
        autoSkippedIds.clear()
        dismissedIds.clear()
        manualSkippedIds.clear()
    }

    /**
     * 用户显式回拖/拖动进度条后调用：
     * - 既往 `autoSkippedIds` 在本集内永久保持，回拖进入已跳过片段绝不二次自动跳；
     * - 若用户主动把进度条拖进某个片段内部，也标记该片段不再自动强跳，尊重用户观看意图。
     */
    fun onUserSeek(targetMs: Long = -1L, segments: List<SkipSegment> = emptyList()) {
        if (targetMs < 0L || segments.isEmpty()) return
        for (segment in segments) {
            if (targetMs >= segment.startMs && targetMs < segment.endMs) {
                autoSkippedIds.add(segment.id)
            }
        }
    }

    fun markDismissed(segmentId: String) {
        dismissedIds.add(segmentId)
    }

    fun markManualSkipped(segmentId: String) {
        manualSkippedIds.add(segmentId)
    }

    fun evaluate(ctx: SkipEvaluationContext): SkipEvaluation {
        if (ctx.segments.isEmpty() || ctx.positionMs < 0L) return SkipEvaluation()
        val segment = ctx.segments.firstOrNull { seg ->
            val effectiveEnd = (seg.endMs - 500L).coerceAtLeast(seg.startMs + 1L)
            ctx.positionMs >= seg.startMs && ctx.positionMs < effectiveEnd
        } ?: return SkipEvaluation()

        val autoSkipEnabled = when (segment.kind) {
            SkipSegmentKind.INTRO -> ctx.autoSkipIntro
            SkipSegmentKind.OUTRO -> ctx.autoSkipOutro
            SkipSegmentKind.RECAP, SkipSegmentKind.PREVIEW -> false
        }

        val canEvaluateAutoSkip = autoSkipEnabled &&
            ctx.isPlaying &&
            !ctx.isSeeking &&
            ctx.resumeReady &&
            !ctx.abLoopActive &&
            !ctx.isUserScrubbing

        if (canEvaluateAutoSkip) {
            if (segment.id in autoSkippedIds) {
                return SkipEvaluation(activePillSegment = null, autoSkipTarget = null)
            }
            if (segment.id !in manualSkippedIds && segment.id !in dismissedIds) {
                autoSkippedIds.add(segment.id)
                return SkipEvaluation(activePillSegment = null, autoSkipTarget = segment)
            }
        }

        if (!ctx.resumeReady ||
            ctx.abLoopActive ||
            ctx.isUserScrubbing ||
            (autoSkipEnabled && segment.id in autoSkippedIds) ||
            segment.id in manualSkippedIds ||
            segment.id in dismissedIds
        ) {
            return SkipEvaluation(activePillSegment = null, autoSkipTarget = null)
        }
        return SkipEvaluation(activePillSegment = segment, autoSkipTarget = null)
    }
}
