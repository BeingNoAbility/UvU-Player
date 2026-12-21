package io.github.beingnoability.uvuplayer.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModelProvider
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistryStore
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueueSnapshotCodec
import io.github.beingnoability.uvuplayer.domain.SettingsLoadState
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.domain.SettingsState
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import io.github.beingnoability.uvuplayer.platform.AndroidAppLogger
import io.github.beingnoability.uvuplayer.platform.isTvDevice
import io.github.beingnoability.uvuplayer.platform.wrapTvNormalizedDensityContext
import io.github.beingnoability.uvuplayer.ui.DisclaimerScreen
import io.github.beingnoability.uvuplayer.ui.SettingsLoadErrorScreen
import io.github.beingnoability.uvuplayer.ui.SettingsLoadingScreen
import io.github.beingnoability.uvuplayer.ui.player.BackKeyEventSymmetryFilter
import io.github.beingnoability.uvuplayer.ui.player.PlayerLaunchRequest
import io.github.beingnoability.uvuplayer.ui.player.PlayerScreen
import io.github.beingnoability.uvuplayer.ui.player.PlayerSessionSettings
import io.github.beingnoability.uvuplayer.ui.player.PlayerSessionViewModel
import io.github.beingnoability.uvuplayer.ui.player.PlayerSessionViewModelFactory
import io.github.beingnoability.uvuplayer.ui.theme.UvUTheme
import kotlinx.coroutines.launch

class PlayerActivity : ComponentActivity() {

    private var playbackQueueToken: String? = null
    private var hardwareKeyHandler: ((KeyEvent) -> Boolean)? = null
    private lateinit var sessionViewModel: PlayerSessionViewModel
    private val activeLaunchRequestState = mutableStateOf<PlayerLaunchRequest?>(null)
    private val activeLaunchForceReloadSeq = mutableIntStateOf(0)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase.wrapTvNormalizedDensityContext())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val isTv = applicationContext.isTvDevice()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(
                OVERRIDE_TRANSITION_OPEN,
                R.anim.uvu_player_enter,
                R.anim.uvu_stay,
            )
            // 仅 TV 覆写退出转场，手机保留系统级预测性返回手势过渡
            if (isTv) {
                overrideActivityTransition(
                    OVERRIDE_TRANSITION_CLOSE,
                    R.anim.uvu_stay,
                    R.anim.uvu_player_exit,
                )
            }
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.uvu_player_enter, R.anim.uvu_stay)
        }
        enableEdgeToEdge()
        hideSystemBars()

        val initialParsed = resolveLaunchRequestFromIntentOrSavedState(intent, savedInstanceState)
        if (initialParsed == null) {
            PlaybackQueueRegistry.remove(intent?.getStringExtra(EXTRA_PLAYBACK_QUEUE_TOKEN))
            playbackQueueToken = null
            finish()
            return
        }
        playbackQueueToken = initialParsed.queueToken
        activeLaunchRequestState.value = initialParsed.request

        val appContext = applicationContext
        val settingsRepo = SettingsRepositoryProvider.get(appContext)
        val appLogger = AndroidAppLogger.get(appContext)
        sessionViewModel = ViewModelProvider(
            this,
            PlayerSessionViewModelFactory(
                appContext = appContext,
                isTvDevice = appContext.isTvDevice(),
                appLogger = appLogger,
            ),
        )[PlayerSessionViewModel::class.java]

        sessionViewModel.onQueueSelectionCommitted = { index, updatedQueue ->
            val token = playbackQueueToken
            if (token != null) {
                PlaybackQueueRegistry.select(token, index)
            }
            val selectedItem = updatedQueue.items[index]
            setIntent(newIntent(this@PlayerActivity, selectedItem, queueTokenOverride = token))
        }

        val originalWindowCallback = window.callback
        if (originalWindowCallback != null) {
            val keySymmetryFilter = BackKeyEventSymmetryFilter()
            window.callback = object : Window.Callback by originalWindowCallback {
                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    val consumed = keySymmetryFilter.dispatch(
                        keyCode = event.keyCode,
                        action = event.action,
                        repeatCount = event.repeatCount,
                        onKeyDown = { hardwareKeyHandler?.invoke(event) == true },
                    )
                    if (consumed) return true
                    return originalWindowCallback.dispatchKeyEvent(event)
                }
            }
        }

        setContent {
            val settings by settingsRepo.state.collectAsState()
            val settingsLoadState by settingsRepo.loadState.collectAsState()
            val scope = rememberCoroutineScope()
            val pendingRequest by activeLaunchRequestState
            val reloadSeq by activeLaunchForceReloadSeq

            val sessionSettings = settings.toPlayerSessionSettings()
            LaunchedEffect(sessionSettings, settings.enableLogs) {
                sessionViewModel.updateSettings(
                    settings = sessionSettings,
                    logger = if (settings.enableLogs) appLogger else null,
                )
            }

            LaunchedEffect(settingsLoadState, settings.disclaimerAccepted, pendingRequest, reloadSeq) {
                val request = pendingRequest ?: return@LaunchedEffect
                if (settingsLoadState == SettingsLoadState.Loaded && settings.disclaimerAccepted) {
                    sessionViewModel.submitLaunchRequest(
                        request = request,
                        settings = sessionSettings,
                        forceReload = reloadSeq > 0,
                    )
                }
            }

            UvUTheme(
                isTv = isTv,
                dynamicColor = settings.dynamicColor,
                themeMode = settings.themeMode,
            ) {
                when (settingsLoadState) {
                    SettingsLoadState.Loading -> SettingsLoadingScreen()
                    is SettingsLoadState.Failed -> SettingsLoadErrorScreen(
                        message = (settingsLoadState as SettingsLoadState.Failed).message,
                        onRetry = { scope.launch { settingsRepo.retryLoad() } },
                        onUseDefaults = { scope.launch { settingsRepo.useDefaultsAfterLoadFailure() } },
                    )
                    SettingsLoadState.Loaded -> {
                        if (!settings.disclaimerAccepted) {
                            DisclaimerScreen(
                                onAgree = {
                                    scope.launch { settingsRepo.update { it.copy(disclaimerAccepted = true) } }
                                },
                                onDisagree = { finishAffinity() },
                            )
                        } else {
                            PlayerScreen(
                                viewModel = sessionViewModel,
                                playbackEndBehavior = settings.playbackEndBehavior,
                                onPlaybackEndBehaviorChange = { behavior ->
                                    scope.launch { settingsRepo.update { it.copy(playbackEndBehavior = behavior) } }
                                },
                                longPressSpeed = settings.longPressSpeed,
                                speedPresets = settings.speedPresets,
                                perfMonitorOverlay = settings.perfMonitorOverlay,
                                onRegisterKeyEventHandler = { handler -> hardwareKeyHandler = handler },
                                onBack = { finish() },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val parsed = resolveLaunchRequestFromIntentOrSavedState(intent, savedInstanceState = null) ?: return
        val nextToken = parsed.queueToken
        if (resolveQueueTokenCleanupOnNewIntent(playbackQueueToken, nextToken)) {
            PlaybackQueueRegistry.remove(playbackQueueToken)
        }
        playbackQueueToken = nextToken
        setIntent(intent)
        activeLaunchRequestState.value = parsed.request
        activeLaunchForceReloadSeq.intValue = activeLaunchForceReloadSeq.intValue + 1
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        playbackQueueToken?.let { outState.putString(STATE_QUEUE_TOKEN, it) }
        val activeQueue = if (::sessionViewModel.isInitialized) {
            sessionViewModel.uiState.value.queue
        } else {
            null
        } ?: PlaybackQueueRegistry.get(playbackQueueToken)
        if (activeQueue != null) {
            PlaybackQueueSnapshotCodec.encode(activeQueue)?.let { snapshot ->
                outState.putString(STATE_QUEUE_SNAPSHOT, snapshot)
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
        }
    }

    override fun finish() {
        // 退出播放器时重置 TV 显示模式，避免刷新率切换状态遗留到桌面或主界面
        runCatching {
            val lp = window.attributes
            if (lp.preferredDisplayModeId != 0) {
                lp.preferredDisplayModeId = 0
                window.attributes = lp
            }
        }
        if (::sessionViewModel.isInitialized) {
            sessionViewModel.prepareForExit()
        }
        super.finish()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.uvu_stay, R.anim.uvu_player_exit)
        }
    }

    override fun onPause() {
        if (isFinishing && ::sessionViewModel.isInitialized) {
            sessionViewModel.prepareForExit()
        }
        super.onPause()
    }

    override fun onDestroy() {
        hardwareKeyHandler = null
        if (::sessionViewModel.isInitialized) {
            sessionViewModel.onQueueSelectionCommitted = null
        }
        if (isFinishing && !isChangingConfigurations) {
            PlaybackQueueRegistry.remove(playbackQueueToken)
        }
        super.onDestroy()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private data class ParsedLaunch(
        val request: PlayerLaunchRequest,
        val queueToken: String?,
    )

    private fun resolveLaunchRequestFromIntentOrSavedState(
        sourceIntent: Intent?,
        savedInstanceState: Bundle?,
    ): ParsedLaunch? {
        var token = sourceIntent?.getStringExtra(EXTRA_PLAYBACK_QUEUE_TOKEN)
            ?: savedInstanceState?.getString(STATE_QUEUE_TOKEN)
        var queue: PlaybackQueue? = PlaybackQueueRegistry.get(token)

        // 进程被杀冷恢复：若内存队列已丢失，从中心滑动窗口快照重建队列并重新注册
        if (queue == null && savedInstanceState != null) {
            val restored = PlaybackQueueSnapshotCodec.decode(savedInstanceState.getString(STATE_QUEUE_SNAPSHOT))
            if (restored != null) {
                token = PlaybackQueueRegistry.register(restored)
                queue = restored
                val item = restored.items[restored.currentIndex]
                if (isPlayerLaunchLocatorValid(item.url, item.mediaKey, item.sourceKind, item.providerId)) {
                    return ParsedLaunch(
                        request = PlayerLaunchRequest(
                            rawUrl = item.url,
                            title = item.title,
                            contentUri = item.contentUri,
                            mediaKey = item.mediaKey,
                            sourceKind = item.sourceKind,
                            providerId = item.providerId,
                            fileSizeBytes = item.fileSizeBytes,
                            metadataBag = item.metadataBag,
                            queue = restored,
                        ),
                        queueToken = token,
                    )
                }
            }
        }

        val rawUrl = sourceIntent?.getStringExtra(EXTRA_URL)
        val title = sourceIntent?.getStringExtra(EXTRA_TITLE) ?: ""
        val contentUri = sourceIntent?.getStringExtra(EXTRA_CONTENT_URI)
        val mediaKey = sourceIntent?.getStringExtra(EXTRA_MEDIA_KEY)
        val rawKindExtra = sourceIntent?.getStringExtra(EXTRA_SOURCE_KIND)
        val providerId = parseProviderId(sourceIntent?.getStringExtra(EXTRA_PROVIDER_ID), rawKindExtra, mediaKey, contentUri)
        val sourceKind = parseSourceKind(rawKindExtra, providerId, mediaKey, contentUri)
        val fileSizeBytes = sourceIntent?.getLongExtra(EXTRA_FILE_SIZE_BYTES, -1L)?.takeIf { it > 0L }
        val requestMetadataBag = readMetadataBagFromIntent(sourceIntent, providerId)

        if (!isPlayerLaunchLocatorValid(rawUrl, mediaKey, sourceKind, providerId)) {
            return null
        }

        return ParsedLaunch(
            request = PlayerLaunchRequest(
                rawUrl = requireNotNull(rawUrl),
                title = title,
                contentUri = contentUri,
                mediaKey = mediaKey,
                sourceKind = sourceKind,
                providerId = providerId,
                fileSizeBytes = fileSizeBytes,
                metadataBag = requestMetadataBag,
                queue = queue,
            ),
            queueToken = token,
        )
    }

    companion object {
        private const val EXTRA_URL = "url"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_CONTENT_URI = "content_uri"
        private const val EXTRA_MEDIA_KEY = "media_key"
        private const val EXTRA_SOURCE_KIND = "source_kind"
        private const val EXTRA_PROVIDER_ID = "provider_id"
        private const val EXTRA_FILE_SIZE_BYTES = "file_size_bytes"
        private const val EXTRA_PLAYBACK_QUEUE_TOKEN = "playback_queue_token"
        private const val EXTRA_META_TMDB_ID = "meta_tmdb_id"
        private const val EXTRA_META_BANGUMI_SUBJECT_ID = "meta_bangumi_subject_id"
        private const val EXTRA_META_SERIES_TITLE = "meta_series_title"
        private const val EXTRA_META_EPISODE_NUMBER = "meta_episode_number"
        private const val EXTRA_META_EPISODE_OFFSET = "meta_episode_offset"
        private const val STATE_QUEUE_TOKEN = "state_playback_queue_token"
        private const val STATE_QUEUE_SNAPSHOT = "state_playback_queue_snapshot"

        fun newIntent(
            context: Context,
            media: PlayableMedia,
            queueTokenOverride: String? = null,
        ): Intent {
            val token = queueTokenOverride ?: media.playbackQueue?.let(PlaybackQueueRegistry::register)
            return Intent(context, PlayerActivity::class.java).apply {
                // 配合 singleTop 实现跨源外部/应用内拉起原地走 onNewIntent 复用单引擎，不叠加 Main/Player 任务栈
                addFlags(PLAYER_LAUNCH_INTENT_FLAGS)
                putExtra(EXTRA_URL, media.url)
                putExtra(EXTRA_TITLE, media.title)
                if (media.contentUri != null) putExtra(EXTRA_CONTENT_URI, media.contentUri)
                if (media.mediaKey != null) putExtra(EXTRA_MEDIA_KEY, media.mediaKey)
                putExtra(EXTRA_SOURCE_KIND, media.sourceKind.name)
                putExtra(EXTRA_PROVIDER_ID, media.providerId)
                if (media.fileSizeBytes != null) putExtra(EXTRA_FILE_SIZE_BYTES, media.fileSizeBytes)
                media.metadataBag?.let { bag ->
                    bag.tmdbId?.takeIf { it > 0L }?.let { putExtra(EXTRA_META_TMDB_ID, it) }
                    bag.bangumiSubjectId?.takeIf { it > 0L }?.let { putExtra(EXTRA_META_BANGUMI_SUBJECT_ID, it) }
                    bag.seriesTitle?.takeIf { it.isNotBlank() }?.let { putExtra(EXTRA_META_SERIES_TITLE, it) }
                    bag.episodeNumber?.takeIf { it > 0 }?.let { putExtra(EXTRA_META_EPISODE_NUMBER, it) }
                    bag.episodeOffset?.let { putExtra(EXTRA_META_EPISODE_OFFSET, it) }
                }
                if (token != null) putExtra(EXTRA_PLAYBACK_QUEUE_TOKEN, token)
            }
        }

        private fun readMetadataBagFromIntent(
            intent: Intent?,
            providerId: String,
        ): PlaybackMetadataBag? {
            if (intent == null) return null
            val tmdbId = intent.getLongExtra(EXTRA_META_TMDB_ID, -1L).takeIf { it > 0L }
            val bangumiSubjectId = intent.getLongExtra(EXTRA_META_BANGUMI_SUBJECT_ID, -1L).takeIf { it > 0L }
            val seriesTitle = intent.getStringExtra(EXTRA_META_SERIES_TITLE)?.takeIf { it.isNotBlank() }
            val episodeNumber = intent.getIntExtra(EXTRA_META_EPISODE_NUMBER, -1).takeIf { it > 0 }
            val episodeOffset = if (intent.hasExtra(EXTRA_META_EPISODE_OFFSET)) {
                intent.getIntExtra(EXTRA_META_EPISODE_OFFSET, 0)
            } else null
            if (
                tmdbId == null &&
                bangumiSubjectId == null &&
                seriesTitle == null &&
                episodeNumber == null &&
                episodeOffset == null
            ) {
                return null
            }
            return PlaybackMetadataBag(
                tmdbId = tmdbId,
                bangumiSubjectId = bangumiSubjectId,
                seriesTitle = seriesTitle,
                episodeNumber = episodeNumber,
                episodeOffset = episodeOffset,
                sourceProviderId = providerId,
            )
        }

        internal fun parseProviderId(
            rawProviderId: String?,
            rawKind: String?,
            mediaKey: String?,
            contentUri: String?,
        ): String {
            if (!rawProviderId.isNullOrBlank()) return rawProviderId
            if (!rawKind.isNullOrBlank()) return rawKind
            return MediaSourceRegistryStore.inferProviderIdFromLocator(mediaKey, contentUri)
        }

        private fun parseSourceKind(
            rawKind: String?,
            providerId: String,
            mediaKey: String?,
            contentUri: String?,
        ): MediaSourceKind {
            rawKind?.let { name ->
                runCatching { return MediaSourceKind.valueOf(name) }
            }
            return MediaSourceRegistry.find(providerId)?.defaultSourceKind
                ?: MediaSourceRegistry.findByMediaLocator(mediaKey, contentUri)?.defaultSourceKind
                ?: MediaSourceKind.EXTERNAL
        }
    }
}

private fun SettingsState.toPlayerSessionSettings(): PlayerSessionSettings = PlayerSessionSettings(
    enginePreference = enginePreference,
    audioPassthroughMode = audioPassthroughMode,
    tvRefreshRateMode = tvRefreshRateMode,
    hdrMode = hdrMode,
    hwdec = hwdec,
    audioOutput = audioOutput,
    cacheSize = cacheSize,
    cacheSecs = cacheSecs,
    allowTlsInsecure = allowTlsInsecure,
    logLevel = logLevel,
    enableLogs = enableLogs,
    subtitleFont = subtitleFont,
    subtitleFontDir = subtitleFontDir,
    subtitleScale = subtitleScale,
    subtitleColor = subtitleColor,
    subtitleBorderSize = subtitleBorderSize,
    subtitleBold = subtitleBold,
    subtitleStyleOverride = subtitleStyleOverride,
    hdrOverlayBrightness = hdrOverlayBrightness,
    danmakuAboveSubtitles = danmakuAboveSubtitles,
    defaultSubtitleTrackPattern = defaultSubtitleTrackPattern,
    defaultAudioTrackPattern = defaultAudioTrackPattern,
    autoLoadSiblingSubtitle = autoLoadSiblingSubtitle,
    subtitleLanguagePreference = subtitleLanguagePreference,
    playbackEndBehavior = playbackEndBehavior,
)

internal const val PLAYER_LAUNCH_INTENT_FLAGS: Int =
    Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP

internal fun resolveQueueTokenCleanupOnNewIntent(
    previousToken: String?,
    nextToken: String?,
): Boolean = previousToken != null && previousToken != nextToken

internal fun isPlayerLaunchLocatorValid(
    rawUrl: String?,
    mediaKey: String?,
    sourceKind: MediaSourceKind,
    providerId: String = sourceKind.name,
): Boolean {
    if (rawUrl.isNullOrBlank()) return false
    val provider = MediaSourceRegistry.find(providerId) ?: return false
    return provider.isValidLaunchLocator(
        PlaybackPrepareRequest(
            url = rawUrl,
            providerId = providerId,
            mediaKey = mediaKey,
        ),
    )
}
