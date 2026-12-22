package io.github.beingnoability.uvuplayer.core.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.core.content.ContextCompat
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.LogLevel

/**
 * 音频焦点与外放防社死（`ACTION_AUDIO_BECOMING_NOISY`）统一控制器。
 *
 * - `minSdk = 26`，直接使用 `AudioFocusRequest`（无 legacy 分支）；
 * - `AUDIOFOCUS_LOSS` → 暂停并放弃焦点；
 * - `AUDIOFOCUS_LOSS_TRANSIENT` → 暂停并保留请求，GAIN 后自动恢复；
 * - `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK` → 临时压低引擎音量至 `0.25x`，GAIN 或放弃焦点时自动还原；
 * - 统一注册唯一 `ACTION_AUDIO_BECOMING_NOISY` 接收器（蓝牙/有线耳机断开时经单一回调走 `_playbackIntent.onUserPause()`，
 *   确保 Media3 与 libmpv 行为与意图状态机 100% 一致）。
 */
internal class AudioFocusController(
    context: Context,
    private val logger: AppLogger?,
    private val onRequestPause: (permanent: Boolean) -> Unit,
    private val onRequestResume: () -> Unit,
    private val onDuckChanged: (ducked: Boolean) -> Unit = {},
    private val onAudioBecomingNoisy: () -> Unit = { onRequestPause(true) },
) : AudioManager.OnAudioFocusChangeListener {

    private val appContext: Context = context.applicationContext ?: context

    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val focusRequest: AudioFocusRequest? = audioManager?.let {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build(),
            )
            .setOnAudioFocusChangeListener(this)
            .build()
    }

    private val focusState = AudioFocusState()
    private val noisyReceiverLock = Any()
    private var noisyReceiverRegistered = false

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                logger?.appEvent("player", "Audio output disconnected (BECOMING_NOISY); auto-pausing", LogLevel.INFO)
                onAudioBecomingNoisy()
            }
        }
    }

    val pausedByAudioFocusLoss: Boolean get() = focusState.waitingForGain
    val isDucked: Boolean get() = focusState.isDucked

    /** 进入播放态：请求焦点并挂载统一 `ACTION_AUDIO_BECOMING_NOISY` 监听（幂等）。 */
    fun requestForPlayback() {
        registerNoisyReceiverIfNeeded()
        val manager = audioManager
        val request = focusRequest
        if (manager == null || request == null) return
        val (needRequest, clearedDuck) = focusState.beginPlaybackRequest()
        if (clearedDuck) onDuckChanged(false)
        if (!needRequest) return
        val granted = manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        focusState.completePlaybackRequest(granted)
        if (!granted) {
            logger?.appEvent("player", "Audio focus request not granted; continuing playback", LogLevel.WARN)
        }
    }

    /** 结束/用户暂停/出错/退出：放弃焦点、复位压低状态并注销 `BECOMING_NOISY` 监听（幂等）。 */
    fun abandonForPlayback() {
        unregisterNoisyReceiverIfNeeded()
        val manager = audioManager
        val request = focusRequest
        val (shouldAbandon, clearedDuck) = focusState.abandon()
        if (clearedDuck) onDuckChanged(false)
        if (manager == null || request == null || !shouldAbandon) return
        runCatching { manager.abandonAudioFocusRequest(request) }
    }

    override fun onAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                val (shouldResume, clearedDuck) = focusState.gain()
                if (clearedDuck) {
                    logger?.appEvent("player", "Audio focus gained; restoring volume from duck", LogLevel.INFO)
                    onDuckChanged(false)
                }
                if (shouldResume) {
                    logger?.appEvent("player", "Audio focus gained; auto-resuming playback", LogLevel.INFO)
                    onRequestResume()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                unregisterNoisyReceiverIfNeeded()
                val manager = audioManager
                val request = focusRequest
                val (shouldAbandon, clearedDuck) = focusState.permanentLoss()
                if (clearedDuck) onDuckChanged(false)
                if (!shouldAbandon) return
                logger?.appEvent("player", "Audio focus permanently lost; pausing and abandoning request", LogLevel.INFO)
                if (manager != null && request != null) {
                    runCatching { manager.abandonAudioFocusRequest(request) }
                }
                onRequestPause(true)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (!focusState.transientLoss()) return
                logger?.appEvent("player", "Audio focus transiently lost; pausing until gain", LogLevel.INFO)
                onRequestPause(false)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (focusState.beginDuck()) {
                    logger?.appEvent("player", "Audio focus transient duck; lowering volume to 25%", LogLevel.INFO)
                    onDuckChanged(true)
                }
            }
        }
    }

    private fun registerNoisyReceiverIfNeeded() {
        synchronized(noisyReceiverLock) {
            if (noisyReceiverRegistered) return
            val registered = runCatching {
                ContextCompat.registerReceiver(
                    appContext,
                    noisyReceiver,
                    IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                true
            }.getOrDefault(false)
            noisyReceiverRegistered = registered
        }
    }

    private fun unregisterNoisyReceiverIfNeeded() {
        synchronized(noisyReceiverLock) {
            if (!noisyReceiverRegistered) return
            noisyReceiverRegistered = false
            runCatching { appContext.unregisterReceiver(noisyReceiver) }
        }
    }

    companion object {
        const val DUCK_VOLUME_FACTOR = 0.25f
    }
}

/** 音频焦点请求状态机；成对状态在同一监视器内更新，避免永久 LOSS 或 Duck 留下陈旧状态。 */
internal class AudioFocusState {
    private var requestActive = false
    private var resumeOnGain = false
    private var ducked = false

    val waitingForGain: Boolean
        @Synchronized get() = resumeOnGain

    val isDucked: Boolean
        @Synchronized get() = ducked

    /** 返回 `(shouldRequestFocus, clearedDuck)`。 */
    @Synchronized
    fun beginPlaybackRequest(): Pair<Boolean, Boolean> {
        resumeOnGain = false
        val clearedDuck = ducked
        ducked = false
        return (!requestActive) to clearedDuck
    }

    @Synchronized
    fun completePlaybackRequest(granted: Boolean) {
        requestActive = granted
    }

    /** 返回 `(shouldAbandonSystemFocus, clearedDuck)`。 */
    @Synchronized
    fun abandon(): Pair<Boolean, Boolean> {
        resumeOnGain = false
        val clearedDuck = ducked
        ducked = false
        val shouldAbandon = requestActive
        requestActive = false
        return shouldAbandon to clearedDuck
    }

    @Synchronized
    fun transientLoss(): Boolean {
        if (!requestActive || resumeOnGain) return false
        resumeOnGain = true
        return true
    }

    @Synchronized
    fun beginDuck(): Boolean {
        if (!requestActive || ducked) return false
        ducked = true
        return true
    }

    @Synchronized
    fun permanentLoss(): Pair<Boolean, Boolean> = abandon()

    /** 返回 `(shouldResume, clearedDuck)`。 */
    @Synchronized
    fun gain(): Pair<Boolean, Boolean> {
        val shouldResume = resumeOnGain
        val clearedDuck = ducked
        if (shouldResume) requestActive = true
        resumeOnGain = false
        ducked = false
        return shouldResume to clearedDuck
    }
}
