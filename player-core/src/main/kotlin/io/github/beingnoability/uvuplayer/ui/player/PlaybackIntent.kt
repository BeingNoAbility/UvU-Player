package io.github.beingnoability.uvuplayer.ui.player

import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerState

internal enum class AudioFocusState {
    NORMAL,
    TRANSIENT_LOSS,
}

internal enum class PlaybackAction {
    NONE,
    PLAY,
    PAUSE,
}

/**
 * 声明式播放意图模型（取代 PlaybackStartGate / pausedByLifecycle / resumeOnNextAttach / triggerResumeStartRetry）。
 *
 * 仅当 `foreground && surfaceAttached && userWantPlay && audioFocusState == NORMAL && resumeApplied`
 * 同时满足且内核不处于 `ENDED` / `ERROR` 终态时，[reconcile] 才发出 [PlaybackAction.PLAY]。
 */
internal data class PlaybackIntent(
    val loadId: Long = 0L,
    val foreground: Boolean = true,
    val surfaceAttached: Boolean = false,
    val userWantPlay: Boolean = true,
    val audioFocusState: AudioFocusState = AudioFocusState.NORMAL,
    val resumeTargetMs: Long? = null,
    val resumeApplied: Boolean = false,
) {
    val shouldPlay: Boolean
        get() = foreground &&
            surfaceAttached &&
            userWantPlay &&
            audioFocusState == AudioFocusState.NORMAL &&
            resumeApplied

    fun onNewLoad(loadId: Long): PlaybackIntent = copy(
        loadId = loadId,
        userWantPlay = true,
        audioFocusState = AudioFocusState.NORMAL,
        resumeTargetMs = null,
        resumeApplied = false,
    )

    fun onForegroundChanged(foreground: Boolean): PlaybackIntent = copy(foreground = foreground)

    fun onSurfaceAttachedChanged(attached: Boolean): PlaybackIntent = copy(surfaceAttached = attached)

    fun onUserPlay(): PlaybackIntent = copy(
        userWantPlay = true,
        audioFocusState = AudioFocusState.NORMAL,
    )

    /** 手动暂停清零瞬时焦点自动恢复，防止后续 AUDIOFOCUS_GAIN 违背用户意图自动续播。 */
    fun onUserPause(): PlaybackIntent = copy(
        userWantPlay = false,
        audioFocusState = AudioFocusState.NORMAL,
    )

    /** AUDIOFOCUS_LOSS（永久丢失）直接置 userWantPlay = false，防止回前台偷跑。 */
    fun onAudioFocusPermanentLoss(): PlaybackIntent = copy(
        userWantPlay = false,
        audioFocusState = AudioFocusState.NORMAL,
    )

    /** AUDIOFOCUS_LOSS_TRANSIENT 仅标记瞬时丢失，保留 userWantPlay 以便焦点归还后自动恢复。 */
    fun onAudioFocusTransientLoss(): PlaybackIntent = copy(
        audioFocusState = AudioFocusState.TRANSIENT_LOSS,
    )

    fun onAudioFocusGain(): PlaybackIntent = copy(
        audioFocusState = AudioFocusState.NORMAL,
    )

    fun onResumeResolved(targetMs: Long?, applied: Boolean = true): PlaybackIntent = copy(
        resumeTargetMs = targetMs,
        resumeApplied = applied,
    )
}

/**
 * 纯函数仲裁当前声明式意图与引擎状态，输出应执行的播放动作。
 * 短路 `ENDED` / `ERROR` 终态，永不向未附着新 `wid` 的表面发 `PLAY`。
 */
internal fun reconcile(
    intent: PlaybackIntent,
    engineState: PlayerState,
    @Suppress("UNUSED_PARAMETER") mediaInfo: MediaInfo? = null,
): PlaybackAction {
    if (intent.loadId <= 0L) return PlaybackAction.NONE
    if (engineState.status == PlaybackStatus.ENDED || engineState.status == PlaybackStatus.ERROR) {
        return PlaybackAction.NONE
    }
    if (engineState.status == PlaybackStatus.IDLE || engineState.status == PlaybackStatus.LOADING) {
        return if (!intent.shouldPlay && !engineState.paused) PlaybackAction.PAUSE else PlaybackAction.NONE
    }
    if (!intent.resumeApplied) {
        return if (!engineState.paused) PlaybackAction.PAUSE else PlaybackAction.NONE
    }
    return if (intent.shouldPlay) {
        if (engineState.paused) PlaybackAction.PLAY else PlaybackAction.NONE
    } else {
        if (!engineState.paused) PlaybackAction.PAUSE else PlaybackAction.NONE
    }
}
