package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.ChapterInfo
import io.github.beingnoability.uvuplayer.core.player.IntroOutroSkipPolicy
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.SkipEvaluationContext
import io.github.beingnoability.uvuplayer.core.player.SkipSegment
import io.github.beingnoability.uvuplayer.core.player.SkipSegmentKind
import io.github.beingnoability.uvuplayer.core.player.SkipSegmentStateMachine
import io.github.beingnoability.uvuplayer.core.player.SwitchablePlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.TrackInfo
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.VideoAspectMode
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.playback.FolderKeyResolver
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefBounds
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefs
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefsRepository
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefsRepositoryImpl
import io.github.beingnoability.uvuplayer.util.formatTimeMs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Immutable
sealed interface AbLoopState {
    data object Off : AbLoopState
    data class PointA(val aMs: Long) : AbLoopState
    data class Active(val aMs: Long, val bMs: Long) : AbLoopState
}

internal sealed interface AbLoopSetBResult {
    data class Activated(val aMs: Long, val bMs: Long) : AbLoopSetBResult
    data object MissingPointA : AbLoopSetBResult
    data class TooClose(val minSpanMs: Long) : AbLoopSetBResult
}

/**
 * 纯时钟驱动的 A-B 片段循环控制器（零媒体核依赖，支持跨引擎 Media3/MPV 1:1 行为）：
 * - 强制 `bMs >= aMs + 1000ms`；
 * - 命中 `positionMs >= bMs` 时施加 500ms 跳回防抖，防止 seek 缓冲帧触发高频重复跳转。
 */
internal class AbLoopController {
    var state: AbLoopState = AbLoopState.Off
        private set

    private var lastLoopSeekMonoMs: Long = Long.MIN_VALUE

    fun setPointA(positionMs: Long): AbLoopState {
        val clampedA = positionMs.coerceAtLeast(0L)
        state = AbLoopState.PointA(clampedA)
        lastLoopSeekMonoMs = Long.MIN_VALUE
        return state
    }

    fun setPointB(positionMs: Long): AbLoopSetBResult {
        val currentA = when (val cur = state) {
            is AbLoopState.PointA -> cur.aMs
            is AbLoopState.Active -> cur.aMs
            AbLoopState.Off -> return AbLoopSetBResult.MissingPointA
        }
        val clampedB = positionMs.coerceAtLeast(0L)
        if (clampedB < currentA + MIN_LOOP_SPAN_MS) {
            return AbLoopSetBResult.TooClose(MIN_LOOP_SPAN_MS)
        }
        state = AbLoopState.Active(currentA, clampedB)
        lastLoopSeekMonoMs = Long.MIN_VALUE
        return AbLoopSetBResult.Activated(currentA, clampedB)
    }

    fun clear(): AbLoopState {
        state = AbLoopState.Off
        lastLoopSeekMonoMs = Long.MIN_VALUE
        return state
    }

    fun evaluatePosition(
        positionMs: Long,
        nowMonoMs: Long,
        isPlaying: Boolean,
        isUserScrubbing: Boolean,
    ): Long? {
        val active = state as? AbLoopState.Active ?: return null
        if (!isPlaying || isUserScrubbing) return null
        if (positionMs < active.bMs) return null
        if (lastLoopSeekMonoMs != Long.MIN_VALUE && nowMonoMs - lastLoopSeekMonoMs < LOOP_TRIGGER_DEBOUNCE_MS) {
            return null
        }
        lastLoopSeekMonoMs = nowMonoMs
        return active.aMs
    }

    companion object {
        const val MIN_LOOP_SPAN_MS = 1_000L
        const val LOOP_TRIGGER_DEBOUNCE_MS = 500L
    }
}

/**
 * 跨集稳定音轨/字幕签名匹配器（基于 `"lang|titlePrefix"` 而非脆弱整数 trackId）。
 */
internal object FolderTrackSignatureMatcher {
    const val SUBTITLE_OFF_SIGNATURE = "OFF"
    private const val TITLE_PREFIX_LEN = 48

    fun buildAudioSignature(track: TrackInfo): String? {
        val lang = track.lang?.trim()?.lowercase().orEmpty()
        val titlePrefix = track.title?.trim()?.lowercase()?.take(TITLE_PREFIX_LEN).orEmpty()
        if (lang.isEmpty() && titlePrefix.isEmpty()) return null
        return "$lang|$titlePrefix".take(FolderPlaybackPrefBounds.MAX_SIGNATURE_LEN)
    }

    fun buildSubtitleSignature(track: TrackInfo?): String? {
        if (track == null) return SUBTITLE_OFF_SIGNATURE
        val lang = track.lang?.trim()?.lowercase().orEmpty()
        val titlePrefix = track.title?.trim()?.lowercase()?.take(TITLE_PREFIX_LEN).orEmpty()
        if (lang.isEmpty() && titlePrefix.isEmpty()) return null
        val extTag = if (track.external) "ext" else "emb"
        return "$lang|$titlePrefix|$extTag".take(FolderPlaybackPrefBounds.MAX_SIGNATURE_LEN)
    }

    fun findMatchingAudioTrackId(tracks: List<TrackInfo>, signature: String?): Int? {
        val clean = signature?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parts = clean.split('|', limit = 2)
        val targetLang = parts.getOrNull(0).orEmpty()
        val targetTitle = parts.getOrNull(1).orEmpty()

        tracks.firstOrNull { buildAudioSignature(it) == clean }?.let { return it.id }
        if (targetLang.isNotEmpty() && targetTitle.isNotEmpty()) {
            tracks.firstOrNull {
                it.lang?.trim()?.lowercase() == targetLang &&
                    it.title?.trim()?.lowercase()?.startsWith(targetTitle) == true
            }?.let { return it.id }
        }
        if (targetLang.isNotEmpty()) {
            tracks.firstOrNull { it.lang?.trim()?.lowercase() == targetLang }?.let { return it.id }
        }
        if (targetTitle.isNotEmpty()) {
            tracks.firstOrNull { it.title?.trim()?.lowercase()?.startsWith(targetTitle) == true }?.let { return it.id }
        }
        return null
    }

    /** 返回匹配的字幕轨 ID，`"OFF"` 返回 `0`，无匹配返回 `null`。 */
    fun findMatchingSubtitleTrackId(tracks: List<TrackInfo>, signature: String?): Int? {
        val clean = signature?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (clean == SUBTITLE_OFF_SIGNATURE) return 0
        val parts = clean.split('|', limit = 3)
        val targetLang = parts.getOrNull(0).orEmpty()
        val targetTitle = parts.getOrNull(1).orEmpty()

        tracks.firstOrNull { buildSubtitleSignature(it) == clean }?.let { return it.id }
        if (targetLang.isNotEmpty() && targetTitle.isNotEmpty()) {
            tracks.firstOrNull {
                it.lang?.trim()?.lowercase() == targetLang &&
                    it.title?.trim()?.lowercase()?.startsWith(targetTitle) == true
            }?.let { return it.id }
        }
        if (targetLang.isNotEmpty() && targetTitle.isEmpty()) {
            tracks.firstOrNull { it.lang?.trim()?.lowercase() == targetLang }?.let { return it.id }
        }
        if (targetTitle.isNotEmpty()) {
            tracks.firstOrNull { it.title?.trim()?.lowercase()?.startsWith(targetTitle) == true }?.let { return it.id }
        }
        return null
    }
}

internal fun shouldOutroSkipJumpNextEpisode(
    endBehavior: PlaybackEndBehavior,
    sleepTimerMode: SleepTimerMode,
    hasNextEpisode: Boolean,
): Boolean = endBehavior == PlaybackEndBehavior.AUTO_NEXT &&
    sleepTimerMode != SleepTimerMode.END_OF_EPISODE &&
    hasNextEpisode

internal interface BingeAndLoopHost {
    val currentUiState: PlayerSessionUiState
    val latestSettings: PlayerSessionSettings
    val activeLoadRequestId: Long
    fun effectivePersistHistory(): Boolean
    fun hasNextEpisode(): Boolean
    fun updateUiState(transform: (PlayerSessionUiState) -> PlayerSessionUiState)
    fun updateRuntimeSettings(transform: (PlayerSessionSettings) -> PlayerSessionSettings)
    fun performInternalSeekTo(targetMs: Long)
    fun selectQueueIndexImmediate(index: Int)
    fun showToast(message: String)
}

/**
 * 追番目录记忆、片头/片尾智能跳过与纯时钟 A-B 循环协调器：
 * - 无痕模式或外部 Intent 严格零读零写 [FolderPlaybackPrefsRepository]；
 * - 统一管理跳过状态机与 A-B 循环防抖，保持 [PlayerSessionViewModel] 简洁清晰。
 */
internal class PlayerBingeAndLoopCoordinator(
    private val appContext: Context?,
    private val scope: CoroutineScope,
    private val engine: SwitchablePlaybackEngine,
    private val host: BingeAndLoopHost,
    private val folderPrefsRepo: FolderPlaybackPrefsRepository = FolderPlaybackPrefsRepositoryImpl.get(
        requireNotNull(appContext) { "appContext is required when folderPrefsRepo is not provided" },
    ),
) {
    private val skipStateMachine = SkipSegmentStateMachine()
    private val abLoopController = AbLoopController()
    private var folderLoadJob: Job? = null

    @Volatile private var currentFolderKey: String? = null
    @Volatile private var currentFolderPrefs: FolderPlaybackPrefs? = null
    @Volatile private var isUserScrubbing: Boolean = false
    @Volatile private var isSeekingInternal: Boolean = false
    @Volatile private var folderAudioAppliedLoadId: Long = -1L
    @Volatile private var folderSubAppliedLoadId: Long = -1L

    private var cachedChapters: List<ChapterInfo> = emptyList()
    private var cachedDurationMs: Long = -1L
    private var cachedPrefs: FolderPlaybackPrefs? = null
    private var cachedSegments: List<SkipSegment> = emptyList()

    fun onNewEpisode(loadId: Long, keepActiveExtensions: Boolean) {
        folderLoadJob?.cancel()
        folderLoadJob = null
        isUserScrubbing = false
        isSeekingInternal = false
        if (!keepActiveExtensions) {
            skipStateMachine.reset(loadId)
            abLoopController.clear()
            currentFolderKey = null
            currentFolderPrefs = null
            folderAudioAppliedLoadId = -1L
            folderSubAppliedLoadId = -1L
            invalidateSegmentCache()
        }
    }

    fun onEpisodePrepared(loadId: Long, prepared: PreparedEpisodeInfo) {
        folderLoadJob?.cancel()
        val persistAllowed = host.effectivePersistHistory()
        val resolvedKey = if (persistAllowed) {
            FolderKeyResolver.resolveForMedia(
                mediaKey = prepared.recordKey,
                sourceKind = prepared.sourceKind,
                fallbackUrl = prepared.recordUrl.ifBlank { prepared.playUrl },
            )
        } else {
            null
        }
        currentFolderKey = resolvedKey
        currentFolderPrefs = null
        invalidateSegmentCache()
        host.updateUiState {
            it.copy(
                folderPrefs = null,
                canPersistFolderPrefs = persistAllowed && resolvedKey != null,
                activeSkipSegment = null,
                abLoopState = abLoopController.state,
            )
        }
        if (!persistAllowed || resolvedKey == null) return

        folderLoadJob = scope.launch {
            val loaded = runSuspendCatching {
                folderPrefsRepo.get(resolvedKey, historyEnabled = true)
            }.getOrNull()
            if (host.activeLoadRequestId != loadId) return@launch
            currentFolderPrefs = loaded
            invalidateSegmentCache()
            host.updateUiState { it.copy(folderPrefs = loaded) }
            if (loaded != null) {
                applyLoadedFolderPlaybackDefaults(loaded)
                tryApplyFolderTracks(engine.tracks.value)
            }
            onPositionTick(engine.position.value)
        }
    }

    private fun applyLoadedFolderPlaybackDefaults(prefs: FolderPlaybackPrefs) {
        prefs.subDelayMs?.let { delayMs ->
            if (host.currentUiState.subDelaySec == 0.0) {
                val sec = delayMs / 1000.0
                host.updateUiState { it.copy(subDelaySec = sec) }
                engine.setSubtitleDelayMs(delayMs.toLong())
            }
        }
        prefs.aspectMode?.let { modeName ->
            val mode = VideoAspectMode.entries.firstOrNull { it.name == modeName }
            if (mode != null && host.currentUiState.videoAspectMode == VideoAspectMode.FIT) {
                host.updateUiState { it.copy(videoAspectMode = mode, activeVideoZoom = 1f) }
                engine.setVideoAspectMode(mode)
            }
        }
    }

    fun tryApplyFolderTracks(trackList: TrackList): Pair<Boolean, Boolean> {
        val loadId = host.activeLoadRequestId
        val prefs = currentFolderPrefs
        if (loadId <= 0L || prefs == null || !host.effectivePersistHistory()) {
            return (folderAudioAppliedLoadId == loadId) to (folderSubAppliedLoadId == loadId)
        }
        val ui = host.currentUiState
        if (folderAudioAppliedLoadId != loadId && !ui.userPickedAudio && trackList.audio.isNotEmpty()) {
            val matchedAudioId = FolderTrackSignatureMatcher.findMatchingAudioTrackId(
                trackList.audio,
                prefs.audioTrackSignature,
            )
            if (matchedAudioId != null) {
                folderAudioAppliedLoadId = loadId
                if (trackList.audio.none { it.id == matchedAudioId && it.selected }) {
                    engine.setAudioTrack(matchedAudioId)
                }
            }
        }
        if (folderSubAppliedLoadId != loadId && !ui.userPickedSubtitle) {
            val subSig = prefs.subtitleTrackSignature?.trim()
            if (subSig == FolderTrackSignatureMatcher.SUBTITLE_OFF_SIGNATURE) {
                folderSubAppliedLoadId = loadId
                engine.setSubtitleTrack(0)
                host.updateUiState { it.copy(userPickedSubtitle = true) }
            } else if (trackList.subtitle.isNotEmpty()) {
                val matchedSubId = FolderTrackSignatureMatcher.findMatchingSubtitleTrackId(
                    trackList.subtitle,
                    subSig,
                )
                if (matchedSubId != null) {
                    folderSubAppliedLoadId = loadId
                    val alreadySelected = if (matchedSubId == 0) {
                        trackList.subtitle.none { it.selected }
                    } else {
                        trackList.subtitle.any { it.id == matchedSubId && it.selected }
                    }
                    if (!alreadySelected) {
                        engine.setSubtitleTrack(matchedSubId)
                    }
                    host.updateUiState { it.copy(userPickedSubtitle = true) }
                }
            }
        }
        return (folderAudioAppliedLoadId == loadId) to (folderSubAppliedLoadId == loadId)
    }

    fun setUserScrubbing(scrubbing: Boolean) {
        isUserScrubbing = scrubbing
        if (scrubbing && host.currentUiState.activeSkipSegment != null) {
            host.updateUiState { it.copy(activeSkipSegment = null) }
        } else if (!scrubbing) {
            onPositionTick(engine.position.value)
        }
    }

    fun onUserSeek(targetMs: Long) {
        val segments = resolveCachedSegments(engine.chapters.value, engine.state.value.durationMs, currentFolderPrefs)
        skipStateMachine.onUserSeek(targetMs, segments)
        onPositionTick(targetMs)
    }

    fun onPositionTick(positionMs: Long) {
        val engineState = engine.state.value
        val isPlaying = !engineState.paused && !engineState.buffering && engineState.status == PlaybackStatus.PLAYING

        val abSeekTarget = abLoopController.evaluatePosition(
            positionMs = positionMs,
            nowMonoMs = SystemClock.elapsedRealtime(),
            isPlaying = isPlaying,
            isUserScrubbing = isUserScrubbing,
        )
        if (abSeekTarget != null) {
            performInternalSeek(abSeekTarget)
            return
        }

        val durationMs = engineState.durationMs
        val segments = resolveCachedSegments(engine.chapters.value, durationMs, currentFolderPrefs)
        val playbackSettings = host.latestSettings.playback
        val evaluation = skipStateMachine.evaluate(
            SkipEvaluationContext(
                positionMs = positionMs,
                segments = segments,
                autoSkipIntro = playbackSettings.autoSkipIntro,
                autoSkipOutro = playbackSettings.autoSkipOutro,
                isPlaying = isPlaying,
                isSeeking = isSeekingInternal || engineState.buffering,
                resumeReady = host.currentUiState.resumeReady,
                abLoopActive = abLoopController.state is AbLoopState.Active,
                isUserScrubbing = isUserScrubbing,
            ),
        )
        val autoTarget = evaluation.autoSkipTarget
        if (autoTarget != null) {
            if (host.currentUiState.activeSkipSegment != null) {
                host.updateUiState { it.copy(activeSkipSegment = null) }
            }
            executeSkipSegment(autoTarget, isAuto = true)
            return
        }
        if (host.currentUiState.activeSkipSegment != evaluation.activePillSegment) {
            host.updateUiState { it.copy(activeSkipSegment = evaluation.activePillSegment) }
        }
    }

    fun triggerSkipSegment(segment: SkipSegment) {
        skipStateMachine.markManualSkipped(segment.id)
        host.updateUiState { it.copy(activeSkipSegment = null) }
        executeSkipSegment(segment, isAuto = false)
    }

    fun dismissSkipSegmentPill() {
        val active = host.currentUiState.activeSkipSegment ?: return
        skipStateMachine.markDismissed(active.id)
        host.updateUiState { it.copy(activeSkipSegment = null) }
    }

    private fun executeSkipSegment(segment: SkipSegment, isAuto: Boolean) {
        val sleepEndOfEpisode = host.currentUiState.sleepTimerMode == SleepTimerMode.END_OF_EPISODE
        val queue = host.currentUiState.queue
        val nextIndex = queue?.let { it.currentIndex + 1 }?.takeIf { it in queue.items.indices }
        val shouldJumpNext = segment.kind == SkipSegmentKind.OUTRO &&
            nextIndex != null &&
            shouldOutroSkipJumpNextEpisode(
                endBehavior = host.latestSettings.playback.playbackEndBehavior,
                sleepTimerMode = host.currentUiState.sleepTimerMode,
                hasNextEpisode = host.hasNextEpisode(),
            )
        if (shouldJumpNext) {
            host.showToast(
                localized(
                    R.string.player_toast_skipped_outro_next,
                    "Skipped outro · Playing next episode",
                ),
            )
            host.selectQueueIndexImmediate(nextIndex)
            return
        }
        val durationMs = engine.state.value.durationMs
        val targetMs = if (durationMs > 0L && (segment.endMs >= durationMs || (segment.kind == SkipSegmentKind.OUTRO && sleepEndOfEpisode))) {
            (durationMs - 500L).coerceAtLeast(0L)
        } else {
            segment.endMs.coerceAtLeast(0L)
        }
        performInternalSeek(targetMs)
        val toastRes = when (segment.kind) {
            SkipSegmentKind.INTRO -> R.string.player_toast_skipped_intro
            SkipSegmentKind.OUTRO -> R.string.player_toast_skipped_outro
            SkipSegmentKind.RECAP -> R.string.player_toast_skipped_recap
            SkipSegmentKind.PREVIEW -> R.string.player_toast_skipped_preview
        }
        val fallback = when (segment.kind) {
            SkipSegmentKind.INTRO -> "Skipped intro"
            SkipSegmentKind.OUTRO -> "Skipped outro"
            SkipSegmentKind.RECAP -> "Skipped recap"
            SkipSegmentKind.PREVIEW -> "Skipped preview"
        }
        if (isAuto || segment.kind == SkipSegmentKind.INTRO || segment.kind == SkipSegmentKind.OUTRO) {
            host.showToast(localized(toastRes, fallback))
        }
    }

    private fun performInternalSeek(targetMs: Long) {
        isSeekingInternal = true
        try {
            host.performInternalSeekTo(targetMs)
        } finally {
            isSeekingInternal = false
        }
    }

    fun markCurrentAsFolderIntroEnd() {
        if (!ensureFolderPrefsWritable()) return
        val posMs = engine.position.value.coerceAtLeast(0L)
        val durationMs = engine.state.value.durationMs
        val introSec = (posMs / 1_000L).toInt()
        val halfMs = if (durationMs > 0L) (durationMs * 0.5).toLong() else Long.MAX_VALUE
        if (introSec !in FolderPlaybackPrefBounds.MIN_SKIP_SEC..FolderPlaybackPrefBounds.MAX_SKIP_SEC ||
            introSec.toLong() * 1_000L >= halfMs
        ) {
            host.showToast(
                localized(
                    R.string.player_toast_folder_intro_invalid,
                    "Intro end must be between 1s and 10 min within the first half",
                ),
            )
            return
        }
        mutateFolderPrefs { it.copy(introSkipSec = introSec) }
        skipStateMachine.clearAllLatches()
        val formatted = formatTimeMs(introSec.toLong() * 1_000L)
        host.showToast(
            localized(
                R.string.player_toast_folder_intro_marked,
                "Folder intro end marked at $formatted",
                formatted,
            ),
        )
    }

    fun markCurrentAsFolderOutroStart() {
        if (!ensureFolderPrefsWritable()) return
        val durationMs = engine.state.value.durationMs
        val posMs = engine.position.value.coerceAtLeast(0L)
        val outroSec = if (durationMs > posMs) ((durationMs - posMs) / 1_000L).toInt() else 0
        if (durationMs <= 0L ||
            outroSec !in FolderPlaybackPrefBounds.MIN_SKIP_SEC..FolderPlaybackPrefBounds.MAX_SKIP_SEC ||
            posMs <= (durationMs * 0.5).toLong()
        ) {
            host.showToast(
                localized(
                    R.string.player_toast_folder_outro_invalid,
                    "Outro start must be within the last 10 min in the second half",
                ),
            )
            return
        }
        mutateFolderPrefs { it.copy(outroSkipSec = outroSec) }
        skipStateMachine.clearAllLatches()
        val formatted = formatTimeMs(outroSec.toLong() * 1_000L)
        host.showToast(
            localized(
                R.string.player_toast_folder_outro_marked,
                "Folder outro set to last $formatted",
                formatted,
            ),
        )
    }

    fun clearFolderSkipPrefs() {
        if (!ensureFolderPrefsWritable()) return
        mutateFolderPrefs { it.copy(introSkipSec = null, outroSkipSec = null) }
        skipStateMachine.clearAllLatches()
        host.updateUiState { it.copy(activeSkipSegment = null) }
        host.showToast(
            localized(
                R.string.player_toast_folder_skip_cleared,
                "Cleared folder intro/outro markers",
            ),
        )
    }

    fun setAutoSkipIntro(enabled: Boolean) {
        host.updateRuntimeSettings { it.copy(playback = it.playback.copy(autoSkipIntro = enabled)) }
        host.updateUiState { it.copy(autoSkipIntro = enabled) }
        appContext?.let { ctx ->
            scope.launch {
                runSuspendCatching {
                    SettingsRepositoryProvider.get(ctx).update {
                        it.copy(playback = it.playback.copy(autoSkipIntro = enabled))
                    }
                }
            }
        }
        onPositionTick(engine.position.value)
    }

    fun setAutoSkipOutro(enabled: Boolean) {
        host.updateRuntimeSettings { it.copy(playback = it.playback.copy(autoSkipOutro = enabled)) }
        host.updateUiState { it.copy(autoSkipOutro = enabled) }
        appContext?.let { ctx ->
            scope.launch {
                runSuspendCatching {
                    SettingsRepositoryProvider.get(ctx).update {
                        it.copy(playback = it.playback.copy(autoSkipOutro = enabled))
                    }
                }
            }
        }
        onPositionTick(engine.position.value)
    }

    fun persistFolderSubDelayMs(delayMs: Int) {
        if (!host.effectivePersistHistory() || currentFolderKey == null) return
        val normalized = delayMs.takeIf { it != 0 }?.coerceIn(
            FolderPlaybackPrefBounds.MIN_SUB_DELAY_MS,
            FolderPlaybackPrefBounds.MAX_SUB_DELAY_MS,
        )
        mutateFolderPrefs { it.copy(subDelayMs = normalized) }
    }

    fun persistFolderAspectMode(mode: VideoAspectMode) {
        if (!host.effectivePersistHistory() || currentFolderKey == null) return
        val stored = mode.name.takeIf { mode != VideoAspectMode.FIT }
        mutateFolderPrefs { it.copy(aspectMode = stored) }
    }

    fun persistFolderAudioTrack(trackId: Int, audioTracks: List<TrackInfo>) {
        if (!host.effectivePersistHistory() || currentFolderKey == null) return
        val track = audioTracks.firstOrNull { it.id == trackId } ?: return
        val sig = FolderTrackSignatureMatcher.buildAudioSignature(track) ?: return
        mutateFolderPrefs { it.copy(audioTrackSignature = sig) }
    }

    fun persistFolderSubtitleTrack(trackId: Int, subtitleTracks: List<TrackInfo>) {
        if (!host.effectivePersistHistory() || currentFolderKey == null) return
        val sig = if (trackId <= 0) {
            FolderTrackSignatureMatcher.SUBTITLE_OFF_SIGNATURE
        } else {
            val track = subtitleTracks.firstOrNull { it.id == trackId } ?: return
            FolderTrackSignatureMatcher.buildSubtitleSignature(track) ?: return
        }
        mutateFolderPrefs { it.copy(subtitleTrackSignature = sig) }
    }

    fun setAbLoopPointA() {
        val posMs = engine.position.value.coerceAtLeast(0L)
        val next = abLoopController.setPointA(posMs)
        host.updateUiState { it.copy(abLoopState = next) }
        val formatted = formatTimeMs(posMs)
        host.showToast(
            localized(
                R.string.player_toast_ab_point_a_set,
                "A-B loop point A set at $formatted",
                formatted,
            ),
        )
    }

    fun setAbLoopPointB() {
        val posMs = engine.position.value.coerceAtLeast(0L)
        when (val result = abLoopController.setPointB(posMs)) {
            is AbLoopSetBResult.Activated -> {
                host.updateUiState { it.copy(abLoopState = abLoopController.state, activeSkipSegment = null) }
                val aLabel = formatTimeMs(result.aMs)
                val bLabel = formatTimeMs(result.bMs)
                host.showToast(
                    localized(
                        R.string.player_toast_ab_loop_active,
                        "A-B loop active: $aLabel – $bLabel",
                        aLabel,
                        bLabel,
                    ),
                )
            }
            AbLoopSetBResult.MissingPointA -> {
                host.showToast(
                    localized(
                        R.string.player_toast_ab_need_point_a,
                        "Set Point A first",
                    ),
                )
            }
            is AbLoopSetBResult.TooClose -> {
                host.showToast(
                    localized(
                        R.string.player_toast_ab_point_b_invalid,
                        "Point B must be at least 1 second after Point A",
                    ),
                )
            }
        }
    }

    fun clearAbLoop() {
        val next = abLoopController.clear()
        host.updateUiState { it.copy(abLoopState = next) }
        host.showToast(
            localized(
                R.string.player_toast_ab_loop_cleared,
                "A-B loop cleared",
            ),
        )
    }

    fun cancelJobs() {
        folderLoadJob?.cancel()
        folderLoadJob = null
    }

    private fun localized(@StringRes resId: Int, fallback: String, vararg args: Any): String =
        appContext?.localizedStringOrFallback(resId, fallback, *args) ?: fallback

    private fun ensureFolderPrefsWritable(): Boolean {
        if (!host.effectivePersistHistory() || currentFolderKey == null) {
            host.showToast(
                localized(
                    R.string.player_toast_folder_skip_unavailable,
                    "Folder skip memory is unavailable in incognito mode or for external links",
                ),
            )
            return false
        }
        return true
    }

    private fun mutateFolderPrefs(transform: (FolderPlaybackPrefs) -> FolderPlaybackPrefs) {
        if (!host.effectivePersistHistory()) return
        val folderKey = currentFolderKey ?: return
        val base = currentFolderPrefs ?: FolderPlaybackPrefs(folderKey = folderKey)
        val updated = transform(base).copy(
            folderKey = folderKey,
            updatedAt = System.currentTimeMillis(),
        )
        val effective = updated.takeUnless { it.isEffectivelyEmpty() }
        currentFolderPrefs = effective
        invalidateSegmentCache()
        host.updateUiState { it.copy(folderPrefs = effective) }
        scope.launch {
            runSuspendCatching {
                folderPrefsRepo.upsert(updated, historyEnabled = true)
            }
        }
    }

    private fun invalidateSegmentCache() {
        cachedDurationMs = -1L
        cachedSegments = emptyList()
    }

    private fun resolveCachedSegments(
        chapters: List<ChapterInfo>,
        durationMs: Long,
        prefs: FolderPlaybackPrefs?,
    ): List<SkipSegment> {
        if (durationMs <= 0L) return emptyList()
        if (cachedDurationMs == durationMs && cachedChapters === chapters && cachedPrefs == prefs) {
            return cachedSegments
        }
        val computed = IntroOutroSkipPolicy.resolveSkipSegments(chapters, durationMs, prefs)
        cachedChapters = chapters
        cachedDurationMs = durationMs
        cachedPrefs = prefs
        cachedSegments = computed
        return computed
    }
}
