package io.github.beingnoability.uvuplayer.domain

import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.HdrMode
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
import kotlinx.coroutines.flow.StateFlow

internal const val DEFAULT_AUDIO_TRACK_PATTERN = "ja-Jpan-JP|Japanese|日本語|日语|日文|\\bja\\b|\\bjpn\\b"
internal const val DEFAULT_SUBTITLE_TRACK_PATTERN =
    "zh-Hans-cn|zh-Hans|Simplified Chinese|简体|简中|中文字幕|\\bchs\\b|\\bsc\\b|zh_CN|zho|chi"

/** 纯净播放器首页默认 Tab。 */
enum class StartupHome {
    MEDIA_SOURCE,
    RECENT;

    companion object {
        fun fromStored(value: String?): StartupHome = when (value) {
            RECENT.name -> RECENT
            else -> MEDIA_SOURCE
        }
    }
}

enum class PlaybackEndBehavior(val label: String) {
    AUTO_NEXT("自动下一集"),
    PAUSE("播完暂停"),
}

/** 外观主题模式（手机默认跟随系统，TV 默认深色）。 */
enum class ThemeMode(val label: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色");

    companion object {
        fun fromStored(value: String?, fallback: ThemeMode): ThemeMode =
            value?.let { raw -> runCatching { valueOf(raw) }.getOrNull() } ?: fallback
    }
}

/**
 * 纯净播放器设置状态（剥离刮削、时间表、海报墙、媒体服务器与同步，以及扩展插件专属配置）。
 */
data class SettingsState(
    // === 播放 ===
    val enginePreference: EnginePreference = EnginePreference.AUTO,
    val audioPassthroughMode: AudioPassthroughMode = AudioPassthroughMode.AUTO,
    val tvRefreshRateMode: TvRefreshRateMode = TvRefreshRateMode.SEAMLESS_ONLY,
    val hwdec: String = defaultHwdec(),
    val audioOutput: String = defaultAudioOutput(),
    val hdrMode: HdrMode = HdrMode.AUTO,
    val cacheSize: Int = 64,
    val cacheSecs: Int = 20,

    // === 性能监测 ===
    val perfMonitorOverlay: Boolean = false,

    // === 倍速 ===
    val speedPresets: List<Float> = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f, 4f),
    val longPressSpeed: Float = 2f,

    // === 字幕与 HDR 叠层 ===
    val subtitleFont: String = "",
    val subtitleFontDir: String? = null,
    val subtitleScale: Float = 1.0f,
    val subtitleColor: String = "#FFFFFFFF",
    val subtitleBorderSize: Float = 2.0f,
    val subtitleBold: Boolean = false,
    val subtitleStyleOverride: String = "no",
    val hdrOverlayBrightness: Float = 0.72f,
    val danmakuAboveSubtitles: Boolean = true,
    val autoLoadSiblingSubtitle: Boolean = true,
    val subtitleLanguagePreference: String = "sc",
    val defaultSubtitleTrackPattern: String = DEFAULT_SUBTITLE_TRACK_PATTERN,
    val defaultAudioTrackPattern: String = DEFAULT_AUDIO_TRACK_PATTERN,

    // === 界面 ===
    val playbackEndBehavior: PlaybackEndBehavior = PlaybackEndBehavior.AUTO_NEXT,
    val dynamicColor: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val startupHome: StartupHome = StartupHome.MEDIA_SOURCE,

    // === 日志 ===
    val enableLogs: Boolean = false,
    val logLevel: String = "info",
    val appLogLevel: String = "info",
    val logDirUri: String? = null,

    // === 安全 ===
    val allowTlsInsecure: Boolean = false,

    // === 首次启动免责声明 ===
    val disclaimerAccepted: Boolean = false,
)

sealed interface SettingsLoadState {
    data object Loading : SettingsLoadState
    data object Loaded : SettingsLoadState
    data class Failed(val message: String) : SettingsLoadState
}

data class SettingsWriteFailure(
    val message: String,
    val retryAvailable: Boolean,
)

interface SettingsRepository {
    val state: StateFlow<SettingsState>
    val loadState: StateFlow<SettingsLoadState>
    val writeFailure: StateFlow<SettingsWriteFailure?>
    suspend fun update(transform: (SettingsState) -> SettingsState)
    suspend fun retryLastUpdate()
    suspend fun dismissWriteFailure()
    suspend fun retryLoad()
    suspend fun useDefaultsAfterLoadFailure()
    suspend fun awaitLoaded()
}
