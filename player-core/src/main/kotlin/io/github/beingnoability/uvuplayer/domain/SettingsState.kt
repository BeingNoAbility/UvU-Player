package io.github.beingnoability.uvuplayer.domain

import androidx.annotation.StringRes
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.AppLanguage
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
import io.github.beingnoability.uvuplayer.core.text.PlayerCjkLexicon
import io.github.beingnoability.uvuplayer.extension.normalizePluginNetworkProxyUrl
import kotlinx.coroutines.flow.StateFlow

internal const val DEFAULT_AUDIO_TRACK_PATTERN = PlayerCjkLexicon.DEFAULT_AUDIO_TRACK_PATTERN
internal const val DEFAULT_SUBTITLE_TRACK_PATTERN = PlayerCjkLexicon.DEFAULT_SUBTITLE_TRACK_PATTERN

/** 纯净播放器首页默认 Tab。 */
enum class StartupHome(@param:StringRes val labelRes: Int) {
    MEDIA_SOURCE(R.string.enum_startup_home_media_source),
    RECENT(R.string.enum_startup_home_recent);

    companion object {
        fun fromStored(value: String?): StartupHome = when (value) {
            RECENT.name -> RECENT
            else -> MEDIA_SOURCE
        }
    }
}

enum class PlaybackEndBehavior(
    @param:StringRes val labelRes: Int,
    @param:StringRes val descriptionRes: Int,
) {
    AUTO_NEXT(
        labelRes = R.string.enum_end_behavior_auto_next,
        descriptionRes = R.string.enum_end_behavior_auto_next_desc,
    ),
    LOOP_LIST(
        labelRes = R.string.enum_end_behavior_loop_list,
        descriptionRes = R.string.enum_end_behavior_loop_list_desc,
    ),
    REPEAT_ONE(
        labelRes = R.string.enum_end_behavior_repeat_one,
        descriptionRes = R.string.enum_end_behavior_repeat_one_desc,
    ),
    SHUFFLE(
        labelRes = R.string.enum_end_behavior_shuffle,
        descriptionRes = R.string.enum_end_behavior_shuffle_desc,
    ),
    PAUSE(
        labelRes = R.string.enum_end_behavior_pause,
        descriptionRes = R.string.enum_end_behavior_pause_desc,
    );

    val autoAdvancesQueue: Boolean
        get() = this == AUTO_NEXT || this == LOOP_LIST || this == SHUFFLE

    fun nextMode(): PlaybackEndBehavior = entries[(ordinal + 1) % entries.size]
}

/** 5.1/7.1 多声道智能立体声下混模式（Media3 C11 DSP 与 MPV `pan=` 1:1 语义对齐）。 */
enum class StereoDownmixMode(@param:StringRes val labelRes: Int) {
    OFF(R.string.enum_stereo_downmix_off),
    STANDARD(R.string.enum_stereo_downmix_standard),
    DIALOGUE_BOOST(R.string.enum_stereo_downmix_dialogue_boost),
}

/** 播放内核、音频与手势子模型。 */
data class PlaybackPrefs(
    val enginePreference: EnginePreference = EnginePreference.AUTO,
    val audioPassthroughMode: AudioPassthroughMode = AudioPassthroughMode.AUTO,
    val stereoDownmixMode: StereoDownmixMode = StereoDownmixMode.OFF,
    val audioVolumeBoostPercent: Int = 100,
    val nightAudioDrc: Boolean = false,
    val tvRefreshRateMode: TvRefreshRateMode = TvRefreshRateMode.SEAMLESS_ONLY,
    val hwdec: String = defaultHwdec(),
    val audioOutput: String = defaultAudioOutput(),
    val cacheSize: Int = 64,
    val playbackEndBehavior: PlaybackEndBehavior = PlaybackEndBehavior.AUTO_NEXT,
    val autoSkipIntro: Boolean = false,
    val autoSkipOutro: Boolean = false,
    val autoLandscapeForWideVideo: Boolean = true,
    val longPressSpeed: Float = 2f,
    val doubleTapSeekSeconds: Int = SettingBounds.DOUBLE_TAP_SEEK_DEFAULT_SECONDS,
    val defaultAudioTrackPattern: String = DEFAULT_AUDIO_TRACK_PATTERN,
)

/** 字幕样式、自动加载与 HDR 叠层子模型。 */
data class SubtitlePrefs(
    val font: String = "",
    val fontDir: String? = null,
    val scale: Float = 1.0f,
    val color: String = "#FFFFFFFF",
    val borderSize: Float = 2.0f,
    val bold: Boolean = false,
    val styleOverride: String = "no",
    val position: Int = 100,
    val backgroundBox: Boolean = false,
    val secondaryPosition: Int = 0,
    val secondaryScale: Float = 0.85f,
    val hdrOverlayBrightness: Float = 0.72f,
    val extensionOverlayAboveSubtitles: Boolean = true,
    val autoLoadSiblingSubtitle: Boolean = true,
    val languagePreference: String = "sc",
    val defaultTrackPattern: String = DEFAULT_SUBTITLE_TRACK_PATTERN,
) {
    fun toSubtitleStyleConfig(): SubtitleStyleConfig = SubtitleStyleConfig(
        font = font,
        fontDir = fontDir,
        scale = scale,
        color = color,
        borderSize = borderSize,
        bold = bold,
        styleOverride = styleOverride,
        hdrBrightness = hdrOverlayBrightness,
        position = position,
        backgroundBox = backgroundBox,
        secondaryPosition = secondaryPosition,
        secondaryScale = secondaryScale,
    )
}

/** 跨协议文件浏览子模型（Local / WebDAV / SMB 共享消费）。 */
data class BrowserPrefs(
    val gridMode: Boolean = false,
    val sortPreset: WebDavSortPreset = WebDavSortPreset.DEFAULT,
    val autoEnterSeasonFolder: Boolean = false,
    val searchDepthLimit: Int = 3,
)

/** 外观、语言、历史隐私与全局扩展代理子模型。 */
data class AppearancePrefs(
    val appLanguage: AppLanguage = AppLanguage.SYSTEM,
    val dynamicColor: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val recordPlaybackHistory: Boolean = true,
    val startupHome: StartupHome = StartupHome.MEDIA_SOURCE,
    val pluginNetworkProxyUrl: String = "",
) {
    fun normalizedPluginProxyUrl(): String? =
        normalizePluginNetworkProxyUrl(pluginNetworkProxyUrl)?.takeIf { it.isNotEmpty() }
}

/** 诊断与性能监测子模型。 */
data class LoggingPrefs(
    val perfMonitorOverlay: Boolean = false,
    val enableLogs: Boolean = false,
    val logLevel: String = "info",
    val appLogLevel: String = "info",
    val logDirUri: String? = null,
)

/**
 * 纯净播放器设置状态（按领域拆分为 5 个不可变嵌套子模型，统一持久化与备份边界）。
 */
data class SettingsState(
    val playback: PlaybackPrefs = PlaybackPrefs(),
    val subtitle: SubtitlePrefs = SubtitlePrefs(),
    val browser: BrowserPrefs = BrowserPrefs(),
    val appearance: AppearancePrefs = AppearancePrefs(),
    val logging: LoggingPrefs = LoggingPrefs(),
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
