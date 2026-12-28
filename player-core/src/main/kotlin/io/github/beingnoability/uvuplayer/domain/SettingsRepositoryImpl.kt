package io.github.beingnoability.uvuplayer.domain

import io.github.beingnoability.uvuplayer.core.platform.AppLanguage
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.platform.StorageBatch
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
import io.github.beingnoability.uvuplayer.extension.normalizePluginNetworkProxyUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SettingsRepositoryImpl(
    private val storage: Storage,
    scope: CoroutineScope,
    private val defaultThemeMode: ThemeMode = ThemeMode.SYSTEM,
) : SettingsRepository {

    private fun defaultSettingsState(): SettingsState = SettingsState(
        appearance = AppearancePrefs(themeMode = defaultThemeMode),
    )

    private val _state = MutableStateFlow(defaultSettingsState())
    override val state = _state.asStateFlow()
    private val _loadState = MutableStateFlow<SettingsLoadState>(SettingsLoadState.Loading)
    override val loadState = _loadState.asStateFlow()
    private val _writeFailure = MutableStateFlow<SettingsWriteFailure?>(null)
    override val writeFailure = _writeFailure.asStateFlow()

    private val loadComplete = CompletableDeferred<Unit>()
    private val updateMutex = Mutex()
    private val loadMutex = Mutex()
    private var pendingSettings: SettingsState? = null

    init {
        scope.launch {
            try {
                loadFromStorage()
            } finally {
                loadComplete.complete(Unit)
            }
        }
    }

    override suspend fun update(transform: (SettingsState) -> SettingsState) {
        loadComplete.await()
        updateMutex.withLock {
            if (_loadState.value != SettingsLoadState.Loaded) return@withLock
            val old = _state.value
            val new = sanitizeState(transform(old))
            try {
                storage.edit { writeSettingsToBatch(new) }
                _state.value = new
                pendingSettings = null
                _writeFailure.value = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                pendingSettings = new
                publishWriteFailure(error)
            }
        }
    }

    override suspend fun retryLastUpdate() {
        loadComplete.await()
        updateMutex.withLock {
            if (_loadState.value != SettingsLoadState.Loaded) return@withLock
            val target = pendingSettings ?: return@withLock
            try {
                storage.edit { writeSettingsToBatch(target) }
                _state.value = target
                pendingSettings = null
                _writeFailure.value = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                publishWriteFailure(error)
            }
        }
    }

    override suspend fun dismissWriteFailure() {
        updateMutex.withLock {
            pendingSettings = null
            _writeFailure.value = null
        }
    }

    private fun publishWriteFailure(error: Throwable) {
        val errorType = error::class.simpleName ?: "UnknownError"
        _writeFailure.value = SettingsWriteFailure(
            message = "Failed to save settings ($errorType); previous settings were kept",
            retryAvailable = pendingSettings != null,
        )
    }

    override suspend fun awaitLoaded() = loadComplete.await()

    override suspend fun retryLoad() {
        loadFromStorage()
    }

    override suspend fun useDefaultsAfterLoadFailure() {
        updateMutex.withLock {
            if (_loadState.value !is SettingsLoadState.Failed) return@withLock
            _state.value = defaultSettingsState()
            _loadState.value = SettingsLoadState.Loaded
        }
    }

    private suspend fun loadFromStorage() {
        loadMutex.withLock {
            updateMutex.withLock {
                val previousLoadState = _loadState.value
                _loadState.value = SettingsLoadState.Loading
                try {
                    _state.value = sanitizeState(loadSettings())
                    _loadState.value = SettingsLoadState.Loaded
                } catch (error: CancellationException) {
                    _loadState.value = previousLoadState
                    throw error
                } catch (error: Throwable) {
                    _state.value = defaultSettingsState()
                    val errorType = error::class.simpleName ?: "UnknownError"
                    _loadState.value = SettingsLoadState.Failed("Failed to load settings ($errorType)")
                }
            }
        }
    }

    private fun sanitizeState(s: SettingsState): SettingsState = s.copy(
        playback = s.playback.copy(
            audioVolumeBoostPercent = s.playback.audioVolumeBoostPercent.coerceIn(
                SettingBounds.VOLUME_BOOST_MIN_PERCENT,
                SettingBounds.VOLUME_BOOST_MAX_PERCENT,
            ),
            hwdec = SettingBounds.sanitizeWhitelisted(s.playback.hwdec, SettingBounds.ALLOWED_HWDEC, defaultHwdec()),
            audioOutput = SettingBounds.sanitizeWhitelisted(
                s.playback.audioOutput,
                SettingBounds.ALLOWED_AUDIO_OUTPUT,
                defaultAudioOutput(),
            ),
            cacheSize = s.playback.cacheSize.coerceIn(SettingBounds.CACHE_SIZE_MIN_MIB, SettingBounds.CACHE_SIZE_MAX_MIB),
            longPressSpeed = SettingBounds.sanitizeFiniteFloat(
                s.playback.longPressSpeed,
                SettingBounds.LONG_PRESS_SPEED_MIN,
                SettingBounds.LONG_PRESS_SPEED_MAX,
                2f,
            ),
            doubleTapSeekSeconds = SettingBounds.sanitizeDoubleTapSeekSeconds(s.playback.doubleTapSeekSeconds),
            defaultAudioTrackPattern = SettingBounds.sanitizeTrackPattern(
                s.playback.defaultAudioTrackPattern,
                DEFAULT_AUDIO_TRACK_PATTERN,
            ),
        ),
        subtitle = s.subtitle.copy(
            font = s.subtitle.font.take(SettingBounds.MAX_SUBTITLE_FONT_LEN),
            scale = SettingBounds.sanitizeFiniteFloat(
                s.subtitle.scale,
                SettingBounds.SUBTITLE_SCALE_MIN,
                SettingBounds.SUBTITLE_SCALE_MAX,
                1.0f,
            ),
            color = s.subtitle.color.takeIf { SettingBounds.HEX_COLOR_REGEX.matches(it) } ?: "#FFFFFFFF",
            borderSize = SettingBounds.sanitizeFiniteFloat(
                s.subtitle.borderSize,
                SettingBounds.SUBTITLE_BORDER_MIN,
                SettingBounds.SUBTITLE_BORDER_MAX,
                2.0f,
            ),
            styleOverride = SettingBounds.sanitizeWhitelisted(
                s.subtitle.styleOverride,
                SettingBounds.ALLOWED_SUBTITLE_STYLE_OVERRIDE,
                "no",
            ),
            position = s.subtitle.position.coerceIn(SettingBounds.SUBTITLE_POSITION_MIN, SettingBounds.SUBTITLE_POSITION_MAX),
            secondaryPosition = s.subtitle.secondaryPosition.coerceIn(
                SettingBounds.SUBTITLE_POSITION_MIN,
                SettingBounds.SUBTITLE_POSITION_MAX,
            ),
            secondaryScale = SettingBounds.sanitizeFiniteFloat(
                s.subtitle.secondaryScale,
                SettingBounds.SECONDARY_SUBTITLE_SCALE_MIN,
                SettingBounds.SECONDARY_SUBTITLE_SCALE_MAX,
                0.85f,
            ),
            hdrOverlayBrightness = SettingBounds.sanitizeFiniteFloat(
                s.subtitle.hdrOverlayBrightness,
                SettingBounds.HDR_OVERLAY_BRIGHTNESS_MIN,
                SettingBounds.HDR_OVERLAY_BRIGHTNESS_MAX,
                0.72f,
            ),
            languagePreference = SettingBounds.sanitizeWhitelisted(
                s.subtitle.languagePreference,
                SettingBounds.ALLOWED_SUBTITLE_LANG_PREFS,
                "sc",
            ),
            defaultTrackPattern = SettingBounds.sanitizeTrackPattern(
                s.subtitle.defaultTrackPattern,
                DEFAULT_SUBTITLE_TRACK_PATTERN,
            ),
        ),
        browser = s.browser.copy(
            searchDepthLimit = snapBrowserSearchDepthLimit(s.browser.searchDepthLimit),
        ),
        appearance = s.appearance.copy(
            pluginNetworkProxyUrl = normalizePluginNetworkProxyUrl(s.appearance.pluginNetworkProxyUrl).orEmpty(),
        ),
        logging = s.logging.copy(
            logLevel = SettingBounds.sanitizeLowercaseWhitelisted(
                s.logging.logLevel,
                SettingBounds.ALLOWED_MPV_LOG_LEVELS,
                "info",
            ),
            appLogLevel = SettingBounds.sanitizeLowercaseWhitelisted(
                s.logging.appLogLevel,
                SettingBounds.ALLOWED_APP_LOG_LEVELS,
                "info",
            ),
        ),
    )

    private suspend fun loadSettings(): SettingsState {
        val snapshot = storage.readSnapshot()
        suspend fun readString(key: String, default: String? = null): String? =
            if (snapshot != null) snapshot.getString(key, default) else storage.getString(key, default)
        suspend fun readBoolean(key: String, default: Boolean = false): Boolean =
            if (snapshot != null) snapshot.getBoolean(key, default) else storage.getBoolean(key, default)
        suspend fun readInt(key: String, default: Int = 0): Int =
            if (snapshot != null) snapshot.getInt(key, default) else storage.getInt(key, default)

        return SettingsState(
            playback = PlaybackPrefs(
                enginePreference = readString("enginePreference", EnginePreference.AUTO.name)
                    ?.let { runCatching { EnginePreference.valueOf(it) }.getOrNull() }
                    ?: EnginePreference.AUTO,
                audioPassthroughMode = readString("audioPassthroughMode", AudioPassthroughMode.AUTO.name)
                    ?.let { runCatching { AudioPassthroughMode.valueOf(it) }.getOrNull() }
                    ?: AudioPassthroughMode.AUTO,
                stereoDownmixMode = readString("stereoDownmixMode", StereoDownmixMode.OFF.name)
                    ?.let { runCatching { StereoDownmixMode.valueOf(it) }.getOrNull() }
                    ?: StereoDownmixMode.OFF,
                audioVolumeBoostPercent = readInt("audioVolumeBoostPercent", 100),
                nightAudioDrc = readBoolean("nightAudioDrc", false),
                tvRefreshRateMode = readString("tvRefreshRateMode", TvRefreshRateMode.SEAMLESS_ONLY.name)
                    ?.let { runCatching { TvRefreshRateMode.valueOf(it) }.getOrNull() }
                    ?: TvRefreshRateMode.SEAMLESS_ONLY,
                hwdec = readString("hwdec", defaultHwdec()) ?: defaultHwdec(),
                audioOutput = readString("audioOutput", defaultAudioOutput()) ?: defaultAudioOutput(),
                cacheSize = readInt("cacheSize", 64),
                playbackEndBehavior = readString("playbackEndBehavior", PlaybackEndBehavior.AUTO_NEXT.name)
                    ?.let { runCatching { PlaybackEndBehavior.valueOf(it) }.getOrNull() }
                    ?: PlaybackEndBehavior.AUTO_NEXT,
                autoSkipIntro = readBoolean("autoSkipIntro", false),
                autoSkipOutro = readBoolean("autoSkipOutro", false),
                autoLandscapeForWideVideo = readBoolean("autoLandscapeForWideVideo", true),
                longPressSpeed = readString("longPressSpeed", "2")?.toFloatOrNull() ?: 2f,
                doubleTapSeekSeconds = readInt("doubleTapSeekSeconds", SettingBounds.DOUBLE_TAP_SEEK_DEFAULT_SECONDS),
                defaultAudioTrackPattern = readString("defaultAudioTrackPattern", DEFAULT_AUDIO_TRACK_PATTERN)
                    ?: DEFAULT_AUDIO_TRACK_PATTERN,
            ),
            subtitle = SubtitlePrefs(
                font = readString("subtitleFont", "") ?: "",
                fontDir = readString("subtitleFontDir", null),
                scale = readString("subtitleScale", "1.0")?.toFloatOrNull() ?: 1.0f,
                color = readString("subtitleColor", "#FFFFFFFF") ?: "#FFFFFFFF",
                borderSize = readString("subtitleBorderSize", "2.0")?.toFloatOrNull() ?: 2.0f,
                bold = readBoolean("subtitleBold", false),
                styleOverride = readString("subtitleStyleOverride", "no") ?: "no",
                position = readInt("subtitlePosition", 100),
                backgroundBox = readBoolean("subtitleBackgroundBox", false),
                secondaryPosition = readInt("secondarySubtitlePosition", 0),
                secondaryScale = readString("secondarySubtitleScale", "0.85")?.toFloatOrNull() ?: 0.85f,
                hdrOverlayBrightness = readString("hdrOverlayBrightness", "0.72")?.toFloatOrNull() ?: 0.72f,
                extensionOverlayAboveSubtitles = readBoolean("extensionOverlayAboveSubtitles", true),
                autoLoadSiblingSubtitle = readBoolean("autoLoadSiblingSubtitle", true),
                languagePreference = readString("subtitleLanguagePreference", "sc") ?: "sc",
                defaultTrackPattern = readString("defaultSubtitleTrackPattern", DEFAULT_SUBTITLE_TRACK_PATTERN)
                    ?: DEFAULT_SUBTITLE_TRACK_PATTERN,
            ),
            browser = BrowserPrefs(
                gridMode = readBoolean("browserGridMode", false),
                sortPreset = WebDavSortPreset.fromValue(readString("webdavSortPreset", "default")),
                autoEnterSeasonFolder = readBoolean("webdavAutoEnterSeasonFolder", false),
                searchDepthLimit = readInt("webdavSearchDepthLimit", 3),
            ),
            appearance = AppearancePrefs(
                appLanguage = AppLanguage.fromStored(readString("appLanguage", AppLanguage.SYSTEM.tag)),
                dynamicColor = readBoolean("dynamicColor", true),
                themeMode = ThemeMode.fromStored(readString("themeMode", null), defaultThemeMode),
                recordPlaybackHistory = readBoolean("recordPlaybackHistory", true),
                startupHome = StartupHome.fromStored(readString("startupHome", StartupHome.MEDIA_SOURCE.name)),
                pluginNetworkProxyUrl = readString("pluginNetworkProxyUrl", "") ?: "",
            ),
            logging = LoggingPrefs(
                perfMonitorOverlay = readBoolean("perfMonitorOverlay", false),
                enableLogs = readBoolean("enableLogs", false),
                logLevel = readString("logLevel", "info") ?: "info",
                appLogLevel = readString("appLogLevel", "info") ?: "info",
                logDirUri = readString("logDirUri", null),
            ),
            disclaimerAccepted = readBoolean("disclaimerAccepted", false),
        )
    }

    private fun StorageBatch.writeSettingsToBatch(s: SettingsState) {
        val p = s.playback
        putString("enginePreference", p.enginePreference.name)
        putString("audioPassthroughMode", p.audioPassthroughMode.name)
        putString("stereoDownmixMode", p.stereoDownmixMode.name)
        putInt("audioVolumeBoostPercent", p.audioVolumeBoostPercent)
        putBoolean("nightAudioDrc", p.nightAudioDrc)
        putString("tvRefreshRateMode", p.tvRefreshRateMode.name)
        putString("hwdec", p.hwdec)
        putString("audioOutput", p.audioOutput)
        putInt("cacheSize", p.cacheSize)
        putString("playbackEndBehavior", p.playbackEndBehavior.name)
        putBoolean("autoSkipIntro", p.autoSkipIntro)
        putBoolean("autoSkipOutro", p.autoSkipOutro)
        putBoolean("autoLandscapeForWideVideo", p.autoLandscapeForWideVideo)
        putString("longPressSpeed", p.longPressSpeed.toString())
        putInt("doubleTapSeekSeconds", p.doubleTapSeekSeconds)
        putString("defaultAudioTrackPattern", p.defaultAudioTrackPattern)

        val sub = s.subtitle
        putString("subtitleFont", sub.font)
        if (sub.fontDir != null) putString("subtitleFontDir", sub.fontDir) else remove("subtitleFontDir")
        putString("subtitleScale", sub.scale.toString())
        putString("subtitleColor", sub.color)
        putString("subtitleBorderSize", sub.borderSize.toString())
        putBoolean("subtitleBold", sub.bold)
        putString("subtitleStyleOverride", sub.styleOverride)
        putInt("subtitlePosition", sub.position)
        putBoolean("subtitleBackgroundBox", sub.backgroundBox)
        putInt("secondarySubtitlePosition", sub.secondaryPosition)
        putString("secondarySubtitleScale", sub.secondaryScale.toString())
        putString("hdrOverlayBrightness", sub.hdrOverlayBrightness.toString())
        putBoolean("extensionOverlayAboveSubtitles", sub.extensionOverlayAboveSubtitles)
        putBoolean("autoLoadSiblingSubtitle", sub.autoLoadSiblingSubtitle)
        putString("subtitleLanguagePreference", sub.languagePreference)
        putString("defaultSubtitleTrackPattern", sub.defaultTrackPattern)

        val b = s.browser
        putBoolean("browserGridMode", b.gridMode)
        putString("webdavSortPreset", b.sortPreset.value)
        putBoolean("webdavAutoEnterSeasonFolder", b.autoEnterSeasonFolder)
        putInt("webdavSearchDepthLimit", b.searchDepthLimit)

        val a = s.appearance
        putString("appLanguage", a.appLanguage.tag)
        putBoolean("dynamicColor", a.dynamicColor)
        putString("themeMode", a.themeMode.name)
        putBoolean("recordPlaybackHistory", a.recordPlaybackHistory)
        putString("startupHome", a.startupHome.name)
        putString("pluginNetworkProxyUrl", a.pluginNetworkProxyUrl)

        val l = s.logging
        putBoolean("perfMonitorOverlay", l.perfMonitorOverlay)
        putBoolean("enableLogs", l.enableLogs)
        putString("logLevel", l.logLevel)
        putString("appLogLevel", l.appLogLevel)
        if (l.logDirUri != null) putString("logDirUri", l.logDirUri) else remove("logDirUri")

        putBoolean("disclaimerAccepted", s.disclaimerAccepted)
    }
}
