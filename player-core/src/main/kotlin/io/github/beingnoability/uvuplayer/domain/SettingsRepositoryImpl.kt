package io.github.beingnoability.uvuplayer.domain

import io.github.beingnoability.uvuplayer.core.platform.AppLanguage
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.platform.StorageBatch
import io.github.beingnoability.uvuplayer.core.platform.StorageSnapshot
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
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

    private fun defaultSettingsState(): SettingsState = SettingsState(themeMode = defaultThemeMode)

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
            val new = transform(old)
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
                    _state.value = loadSettings()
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

    private suspend fun loadSettings(): SettingsState {
        val snapshot = storage.readSnapshot()
        suspend fun readString(key: String, default: String? = null): String? =
            if (snapshot != null) snapshot.getString(key, default) else storage.getString(key, default)
        suspend fun readBoolean(key: String, default: Boolean = false): Boolean =
            if (snapshot != null) snapshot.getBoolean(key, default) else storage.getBoolean(key, default)
        suspend fun readInt(key: String, default: Int = 0): Int =
            if (snapshot != null) snapshot.getInt(key, default) else storage.getInt(key, default)

        return SettingsState(
            enginePreference = readString("enginePreference", EnginePreference.AUTO.name)
                ?.let { runCatching { EnginePreference.valueOf(it) }.getOrNull() }
                ?: EnginePreference.AUTO,
            audioPassthroughMode = readString("audioPassthroughMode", AudioPassthroughMode.AUTO.name)
                ?.let { runCatching { AudioPassthroughMode.valueOf(it) }.getOrNull() }
                ?: AudioPassthroughMode.AUTO,
            audioVolumeBoostPercent = readInt("audioVolumeBoostPercent", 100).coerceIn(100, 200),
            nightAudioDrc = readBoolean("nightAudioDrc", false),
            tvRefreshRateMode = readString("tvRefreshRateMode", TvRefreshRateMode.SEAMLESS_ONLY.name)
                ?.let { runCatching { TvRefreshRateMode.valueOf(it) }.getOrNull() }
                ?: TvRefreshRateMode.SEAMLESS_ONLY,
            hwdec = readString("hwdec", defaultHwdec()) ?: defaultHwdec(),
            audioOutput = readString("audioOutput", defaultAudioOutput()) ?: defaultAudioOutput(),
            cacheSize = readInt("cacheSize", 64),
            cacheSecs = readInt("cacheSecs", 20),
            perfMonitorOverlay = readBoolean("perfMonitorOverlay", false),
            longPressSpeed = readString("longPressSpeed", "2")?.toFloatOrNull() ?: 2f,
            subtitleFont = readString("subtitleFont", "") ?: "",
            subtitleFontDir = readString("subtitleFontDir", null),
            subtitleScale = (readString("subtitleScale", "1.0")?.toFloatOrNull() ?: 1.0f).coerceIn(0.5f, 2.5f),
            subtitleColor = readString("subtitleColor", "#FFFFFFFF") ?: "#FFFFFFFF",
            subtitleBorderSize = (readString("subtitleBorderSize", "2.0")?.toFloatOrNull() ?: 2.0f).coerceIn(0f, 5f),
            subtitleBold = readBoolean("subtitleBold", false),
            subtitleStyleOverride = readString("subtitleStyleOverride", "no") ?: "no",
            subtitlePosition = readInt("subtitlePosition", 100).coerceIn(0, 100),
            subtitleBackgroundBox = readBoolean("subtitleBackgroundBox", false),
            secondarySubtitlePosition = readInt("secondarySubtitlePosition", 0).coerceIn(0, 100),
            secondarySubtitleScale = (readString("secondarySubtitleScale", "0.85")?.toFloatOrNull() ?: 0.85f)
                .coerceIn(0.5f, 1.5f),
            hdrOverlayBrightness = (readString("hdrOverlayBrightness", "0.72")?.toFloatOrNull() ?: 0.72f)
                .coerceIn(0.4f, 1.0f),
            extensionOverlayAboveSubtitles = readBoolean("extensionOverlayAboveSubtitles", true),
            autoLoadSiblingSubtitle = readBoolean("autoLoadSiblingSubtitle", true),
            subtitleLanguagePreference = readString("subtitleLanguagePreference", "sc") ?: "sc",
            defaultSubtitleTrackPattern = readString("defaultSubtitleTrackPattern", DEFAULT_SUBTITLE_TRACK_PATTERN)
                ?: DEFAULT_SUBTITLE_TRACK_PATTERN,
            defaultAudioTrackPattern = readString("defaultAudioTrackPattern", DEFAULT_AUDIO_TRACK_PATTERN)
                ?: DEFAULT_AUDIO_TRACK_PATTERN,
            appLanguage = AppLanguage.fromStored(readString("appLanguage", AppLanguage.SYSTEM.tag)),
            playbackEndBehavior = readString("playbackEndBehavior", PlaybackEndBehavior.AUTO_NEXT.name)
                ?.let { runCatching { PlaybackEndBehavior.valueOf(it) }.getOrNull() }
                ?: PlaybackEndBehavior.AUTO_NEXT,
            autoLandscapeForWideVideo = readBoolean("autoLandscapeForWideVideo", true),
            dynamicColor = readBoolean("dynamicColor", true),
            themeMode = ThemeMode.fromStored(readString("themeMode", null), defaultThemeMode),
            recordPlaybackHistory = readBoolean("recordPlaybackHistory", true),
            browserGridMode = readBoolean("browserGridMode", false),
            startupHome = StartupHome.fromStored(readString("startupHome", StartupHome.MEDIA_SOURCE.name)),
            enableLogs = readBoolean("enableLogs", false),
            logLevel = readString("logLevel", "info") ?: "info",
            appLogLevel = readString("appLogLevel", "info") ?: "info",
            logDirUri = readString("logDirUri", null),
            disclaimerAccepted = readBoolean("disclaimerAccepted", false),
        )
    }

    private fun StorageBatch.writeSettingsToBatch(s: SettingsState) {
        putString("enginePreference", s.enginePreference.name)
        putString("audioPassthroughMode", s.audioPassthroughMode.name)
        putInt("audioVolumeBoostPercent", s.audioVolumeBoostPercent.coerceIn(100, 200))
        putBoolean("nightAudioDrc", s.nightAudioDrc)
        putString("tvRefreshRateMode", s.tvRefreshRateMode.name)
        putString("hwdec", s.hwdec)
        putString("audioOutput", s.audioOutput)
        putInt("cacheSize", s.cacheSize)
        putInt("cacheSecs", s.cacheSecs)
        putBoolean("perfMonitorOverlay", s.perfMonitorOverlay)
        putString("longPressSpeed", s.longPressSpeed.toString())
        putString("subtitleFont", s.subtitleFont)
        val fontDir = s.subtitleFontDir
        if (fontDir != null) putString("subtitleFontDir", fontDir) else remove("subtitleFontDir")
        putString("subtitleScale", s.subtitleScale.toString())
        putString("subtitleColor", s.subtitleColor)
        putString("subtitleBorderSize", s.subtitleBorderSize.toString())
        putBoolean("subtitleBold", s.subtitleBold)
        putString("subtitleStyleOverride", s.subtitleStyleOverride)
        putInt("subtitlePosition", s.subtitlePosition.coerceIn(0, 100))
        putBoolean("subtitleBackgroundBox", s.subtitleBackgroundBox)
        putInt("secondarySubtitlePosition", s.secondarySubtitlePosition.coerceIn(0, 100))
        putString("secondarySubtitleScale", s.secondarySubtitleScale.coerceIn(0.5f, 1.5f).toString())
        putString("hdrOverlayBrightness", s.hdrOverlayBrightness.toString())
        putBoolean("extensionOverlayAboveSubtitles", s.extensionOverlayAboveSubtitles)
        putBoolean("autoLoadSiblingSubtitle", s.autoLoadSiblingSubtitle)
        putString("subtitleLanguagePreference", s.subtitleLanguagePreference)
        putString("defaultSubtitleTrackPattern", s.defaultSubtitleTrackPattern)
        putString("defaultAudioTrackPattern", s.defaultAudioTrackPattern)
        putString("appLanguage", s.appLanguage.tag)
        putString("playbackEndBehavior", s.playbackEndBehavior.name)
        putBoolean("autoLandscapeForWideVideo", s.autoLandscapeForWideVideo)
        putBoolean("dynamicColor", s.dynamicColor)
        putString("themeMode", s.themeMode.name)
        putBoolean("recordPlaybackHistory", s.recordPlaybackHistory)
        putBoolean("browserGridMode", s.browserGridMode)
        putString("startupHome", s.startupHome.name)
        putBoolean("enableLogs", s.enableLogs)
        putString("logLevel", s.logLevel)
        putString("appLogLevel", s.appLogLevel)
        val dir = s.logDirUri
        if (dir != null) putString("logDirUri", dir) else remove("logDirUri")
        putBoolean("disclaimerAccepted", s.disclaimerAccepted)
    }
}
