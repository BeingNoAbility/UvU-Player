package io.github.beingnoability.uvuplayer.core.player

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import kotlin.math.abs

/**
 * 框架原生 `android.media.session.MediaSession` 统一会话桥（API 21+，零额外依赖）。
 *
 * 刻意不引入 `androidx.media3:media3-session`：本播放器采用 Media3 / libmpv 双核无缝切换，
 * 框架 `MediaSession` 由 `PlayerSessionViewModel` 单源驱动，天然对双核 100% 一致，
 * 完整打通蓝牙耳机播控、锁屏播控、Android TV HDMI-CEC 与 Google TV 手机虚拟遥控器。
 */
internal class PlayerMediaSessionController(
    context: Context,
    private val onPlay: () -> Unit,
    private val onPause: () -> Unit,
    private val onStop: () -> Unit,
    private val onSkipToNext: () -> Unit,
    private val onSkipToPrevious: () -> Unit,
    private val onSeekTo: (Long) -> Unit,
    private val onSeekByDelta: (Long) -> Unit,
) {
    private val appContext = context.applicationContext ?: context
    private val mainHandler = runCatching { Handler(Looper.getMainLooper()) }.getOrNull()

    private val session: MediaSession? = runCatching {
        MediaSession(appContext, SESSION_TAG).apply {
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() = this@PlayerMediaSessionController.onPlay()
                    override fun onPause() = this@PlayerMediaSessionController.onPause()
                    override fun onStop() = this@PlayerMediaSessionController.onStop()
                    override fun onSkipToNext() = this@PlayerMediaSessionController.onSkipToNext()
                    override fun onSkipToPrevious() = this@PlayerMediaSessionController.onSkipToPrevious()
                    override fun onSeekTo(pos: Long) = this@PlayerMediaSessionController.onSeekTo(pos)
                    override fun onFastForward() = this@PlayerMediaSessionController.onSeekByDelta(SKIP_DELTA_MS)
                    override fun onRewind() = this@PlayerMediaSessionController.onSeekByDelta(-SKIP_DELTA_MS)
                },
                mainHandler,
            )
        }
    }.getOrNull()

    private var lastTitle: String? = null
    private var lastDurationMs: Long = -1L
    private var lastPbState: Int = PlaybackState.STATE_NONE
    private var lastActions: Long = 0L
    private var lastSpeed: Float = 0f
    private var lastReportedPosMs: Long = -1L
    private var released = false

    fun updateMetadata(title: String, durationMs: Long) {
        val activeSession = session ?: return
        if (released) return
        val normalizedDuration = durationMs.coerceAtLeast(0L)
        if (title == lastTitle && normalizedDuration == lastDurationMs) return
        lastTitle = title
        lastDurationMs = normalizedDuration
        runCatching {
            val metadata = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, normalizedDuration)
                .build()
            activeSession.setMetadata(metadata)
        }
    }

    fun updatePlaybackState(
        state: PlayerState,
        positionMs: Long,
        hasPrevious: Boolean,
        hasNext: Boolean,
        force: Boolean = false,
    ) {
        val activeSession = session ?: return
        if (released) return
        val pbState = mapPlaybackState(state)
        val actions = buildMediaSessionActions(hasPrevious = hasPrevious, hasNext = hasNext)
        val speed = if (pbState == PlaybackState.STATE_PLAYING) state.rate.coerceAtLeast(0.1f) else 0f
        val safePos = positionMs.coerceAtLeast(0L)
        val posDrifted = lastReportedPosMs < 0L || abs(safePos - lastReportedPosMs) >= POSITION_SYNC_THRESHOLD_MS
        if (!force &&
            pbState == lastPbState &&
            actions == lastActions &&
            abs(speed - lastSpeed) < 0.001f &&
            !posDrifted
        ) {
            return
        }
        lastPbState = pbState
        lastActions = actions
        lastSpeed = speed
        lastReportedPosMs = safePos
        runCatching {
            val shouldBeActive = pbState != PlaybackState.STATE_NONE && pbState != PlaybackState.STATE_ERROR
            if (activeSession.isActive != shouldBeActive) {
                activeSession.isActive = shouldBeActive
            }
            val playbackState = PlaybackState.Builder()
                .setActions(actions)
                .setState(pbState, safePos, speed)
                .build()
            activeSession.setPlaybackState(playbackState)
        }
    }

    fun release() {
        if (released) return
        released = true
        session?.let { s ->
            runCatching { s.isActive = false }
            runCatching { s.setCallback(null) }
            runCatching { s.release() }
        }
    }

    companion object {
        private const val SESSION_TAG = "UvUPlayerMediaSession"
        private const val SKIP_DELTA_MS = 10_000L
        private const val POSITION_SYNC_THRESHOLD_MS = 1_500L

        internal fun mapPlaybackState(state: PlayerState): Int = when {
            state.status == PlaybackStatus.ERROR -> PlaybackState.STATE_ERROR
            state.status == PlaybackStatus.IDLE -> PlaybackState.STATE_NONE
            state.status == PlaybackStatus.ENDED -> PlaybackState.STATE_PAUSED
            state.buffering && !state.paused -> PlaybackState.STATE_BUFFERING
            state.paused -> PlaybackState.STATE_PAUSED
            state.status == PlaybackStatus.PLAYING || state.status == PlaybackStatus.READY ->
                PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_BUFFERING
        }

        internal fun buildMediaSessionActions(hasPrevious: Boolean, hasNext: Boolean): Long {
            var actions = PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_STOP or
                PlaybackState.ACTION_SEEK_TO or
                PlaybackState.ACTION_FAST_FORWARD or
                PlaybackState.ACTION_REWIND
            if (hasPrevious) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
            if (hasNext) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
            return actions
        }
    }
}
