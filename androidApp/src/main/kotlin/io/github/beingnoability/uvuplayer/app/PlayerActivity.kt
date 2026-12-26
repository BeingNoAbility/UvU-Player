package io.github.beingnoability.uvuplayer.app

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.KeyEvent
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import io.github.beingnoability.uvuplayer.core.platform.wrapAppLocaleContext
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.ui.player.clampPipAspectRatio
import io.github.beingnoability.uvuplayer.ui.player.shouldAutoEnterPip
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistryStore
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueueSnapshotCodec
import io.github.beingnoability.uvuplayer.domain.SettingsLoadState
import io.github.beingnoability.uvuplayer.domain.SettingsRepository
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch

open class PlayerActivity : ComponentActivity(), ManagedPlayerHost {

    override val hostId: Long = ActivePlayerHostCoordinator.allocateHostId()

    protected open val isExternalHost: Boolean = false
    private var playbackQueueToken: String? = null
    private var hardwareKeyHandler: ((KeyEvent) -> Boolean)? = null
    protected lateinit var sessionViewModel: PlayerSessionViewModel
    protected fun isSessionViewModelInitialized(): Boolean = ::sessionViewModel.isInitialized
    protected val activeLaunchRequestState = mutableStateOf<PlayerLaunchRequest?>(null)
    protected val activeLaunchForceReloadSeq = mutableIntStateOf(0)
    private val isInPipModeState = mutableStateOf(false)
    private var videoSourceRectHint: Rect? = null
    private var pipActionReceiverRegistered = false
    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_PIP_TOGGLE_PLAY_PAUSE) return
            if (!::sessionViewModel.isInitialized) return
            if (sessionViewModel.engineState.value.paused) {
                sessionViewModel.requestPlay()
            } else {
                sessionViewModel.requestPause()
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase.wrapAppLocaleContext().wrapTvNormalizedDensityContext())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 进入播放页立即中断全部在途目录封面探测，让出 SMB/WebDAV 连接与带宽给视频起播
        io.github.beingnoability.uvuplayer.ui.browser.FolderCoverRepositoryProvider.getIfInitialized()?.cancelActiveProbes()
        val isTv = applicationContext.isTvDevice()
        configureWindowTransitions(isTv)
        enableEdgeToEdge()
        hideSystemBars()

        if (!onInitializeHostLaunch(savedInstanceState)) {
            finish()
            return
        }

        val appContext = applicationContext
        val settingsRepo = SettingsRepositoryProvider.get(appContext)
        val appLogger = AndroidAppLogger.get(appContext)
        initializeSessionViewModel(appContext, isTv, appLogger)
        registerPipActionReceiverIfNeeded(isTv)
        installBackKeySymmetryCallback()

        setContent {
            PlayerActivityRootContent(
                isTv = isTv,
                settingsRepo = settingsRepo,
                appLogger = appLogger,
            )
        }
    }

    private fun configureWindowTransitions(isTv: Boolean) {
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
    }

    private fun initializeSessionViewModel(
        appContext: Context,
        isTv: Boolean,
        appLogger: AndroidAppLogger,
    ) {
        sessionViewModel = ViewModelProvider(
            this,
            PlayerSessionViewModelFactory(
                appContext = appContext,
                isTvDevice = isTv,
                appLogger = appLogger,
            ),
        )[PlayerSessionViewModel::class.java]

        sessionViewModel.awaitPreviousHostRelease = {
            ActivePlayerHostCoordinator.awaitPreviousRelease()
        }
        sessionViewModel.onTerminalPlaybackCompleted = {
            onHostTerminalPlaybackCompleted()
        }
        sessionViewModel.onQueueSelectionCommitted = { index, updatedQueue ->
            val selectedItem = updatedQueue.items[index]
            onHostQueueSelectionCommitted(index, updatedQueue, selectedItem)
        }
        sessionViewModel.onRequestExitFromMediaStop = { finish() }
    }

    private fun registerPipActionReceiverIfNeeded(isTv: Boolean) {
        if (isTv) return
        pipActionReceiverRegistered = runCatching {
            ContextCompat.registerReceiver(
                this,
                pipActionReceiver,
                IntentFilter(ACTION_PIP_TOGGLE_PLAY_PAUSE),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            true
        }.getOrDefault(false)
    }

    private fun installBackKeySymmetryCallback() {
        val originalWindowCallback = window.callback ?: return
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

    @Composable
    private fun PlayerActivityRootContent(
        isTv: Boolean,
        settingsRepo: SettingsRepository,
        appLogger: AndroidAppLogger,
    ) {
        val settings by settingsRepo.state.collectAsState()
        val settingsLoadState by settingsRepo.loadState.collectAsState()
        val engineState by sessionViewModel.engineState.collectAsState()
        val mediaInfo by sessionViewModel.mediaInfo.collectAsState()
        val isInPipMode by isInPipModeState
        val scope = rememberCoroutineScope()
        val pendingRequest by activeLaunchRequestState
        val reloadSeq by activeLaunchForceReloadSeq

        LaunchedEffect(
            isTv,
            engineState.paused,
            engineState.status,
            mediaInfo?.width,
            mediaInfo?.height,
            mediaInfo?.rotation,
            mediaInfo?.pixelWidthHeightRatio,
        ) {
            if (!isTv) {
                updatePipParams(
                    isPlaying = isActivelyPlayingForPip(engineState.paused, engineState.status),
                    videoWidth = mediaInfo?.effectiveDisplayWidth ?: 0,
                    videoHeight = mediaInfo?.effectiveDisplayHeight ?: 0,
                )
            }
        }

        val sessionSettings = settings.toPlayerSessionSettings()
        LaunchedEffect(sessionSettings, settings.logging.enableLogs) {
            sessionViewModel.updateSettings(
                settings = sessionSettings,
                logger = if (settings.logging.enableLogs) appLogger else null,
            )
        }

        LaunchedEffect(settingsLoadState, settings.disclaimerAccepted, pendingRequest, reloadSeq) {
            val request = pendingRequest ?: return@LaunchedEffect
            if (settingsLoadState == SettingsLoadState.Loaded && settings.disclaimerAccepted) {
                sessionViewModel.submitLaunchRequest(
                    request = request,
                    settings = sessionSettings,
                    forceReload = reloadSeq > 0,
                    isNewHostLaunch = true,
                )
            }
        }

        UvUTheme(
            isTv = isTv,
            dynamicColor = settings.appearance.dynamicColor,
            themeMode = settings.appearance.themeMode,
        ) {
            when (val currentLoadState = settingsLoadState) {
                SettingsLoadState.Loading -> SettingsLoadingScreen()
                is SettingsLoadState.Failed -> SettingsLoadErrorScreen(
                    message = currentLoadState.message,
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
                        if (pendingRequest != null) {
                            PlayerScreen(
                                viewModel = sessionViewModel,
                                playbackEndBehavior = settings.playback.playbackEndBehavior,
                                onPlaybackEndBehaviorChange = { behavior ->
                                    scope.launch {
                                        settingsRepo.update { it.copy(playback = it.playback.copy(playbackEndBehavior = behavior)) }
                                    }
                                },
                                autoLandscapeForWideVideo = settings.playback.autoLandscapeForWideVideo,
                                longPressSpeed = settings.playback.longPressSpeed,
                                perfMonitorOverlay = settings.logging.perfMonitorOverlay,
                                isInPipMode = isInPipMode,
                                onVideoBoundsChanged = { rect ->
                                    videoSourceRectHint = rect
                                    if (!isTv) {
                                        val s = sessionViewModel.engineState.value
                                        val info = sessionViewModel.mediaInfo.value
                                        updatePipParams(
                                            isPlaying = isActivelyPlayingForPip(s.paused, s.status),
                                            videoWidth = info?.effectiveDisplayWidth ?: 0,
                                            videoHeight = info?.effectiveDisplayHeight ?: 0,
                                        )
                                    }
                                },
                                onRegisterKeyEventHandler = { handler -> hardwareKeyHandler = handler },
                                onBack = { finish() },
                            )
                        }
                        AdditionalHostOverlay(isTv = isTv)
                    }
                }
            }
        }
    }

    protected open fun onInitializeHostLaunch(savedInstanceState: Bundle?): Boolean {
        val initialParsed = resolveLaunchRequestFromIntentOrSavedState(intent, savedInstanceState)
        if (initialParsed == null) {
            PlaybackQueueRegistry.remove(intent?.getStringExtra(EXTRA_PLAYBACK_QUEUE_TOKEN))
            playbackQueueToken = null
            return false
        }
        ActivePlayerHostCoordinator.claimHost(this)
        playbackQueueToken = initialParsed.queueToken
        activeLaunchRequestState.value = initialParsed.request
        return true
    }

    protected open fun onHostQueueSelectionCommitted(
        index: Int,
        updatedQueue: PlaybackQueue,
        selectedItem: PlayableMedia,
    ) {
        val token = playbackQueueToken ?: PlaybackQueueRegistry.register(updatedQueue).also {
            playbackQueueToken = it
        }
        PlaybackQueueRegistry.select(token, index)
        setIntent(newIntent(this@PlayerActivity, selectedItem, queueTokenOverride = token))
    }

    protected open fun onHostTerminalPlaybackCompleted() {}

    protected open fun onBeforeHostFinish(completedNormally: Boolean) {}

    @androidx.compose.runtime.Composable
    protected open fun AdditionalHostOverlay(isTv: Boolean) {}

    override fun preemptForNewHost(): Deferred<Unit> {
        onBeforeHostFinish(completedNormally = false)
        val releaseDeferred = if (::sessionViewModel.isInitialized) {
            sessionViewModel.releaseImmediatelyForPreemption()
        } else {
            CompletableDeferred(Unit)
        }
        val finishAction = {
            if (!isFinishing && !isDestroyed) {
                if (isInPictureInPictureMode) {
                    finishAndRemoveTask()
                } else {
                    finish()
                }
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            finishAction()
        } else {
            runOnUiThread(finishAction)
        }
        return releaseDeferred
    }

    final override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        onHostNewIntent(intent)
    }

    protected open fun onHostNewIntent(intent: Intent) {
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
        if (isExternalHost) return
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
        onBeforeHostFinish(completedNormally = false)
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

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            ::sessionViewModel.isInitialized &&
            !isInPictureInPictureMode
        ) {
            val s = sessionViewModel.engineState.value
            val isPlaying = isActivelyPlayingForPip(s.paused, s.status)
            if (shouldAutoEnterPip(isTv = applicationContext.isTvDevice(), isFinishing = isFinishing, isPlaying = isPlaying)) {
                val info = sessionViewModel.mediaInfo.value
                runCatching {
                    enterPictureInPictureMode(
                        buildPipParams(
                            isPlaying = isPlaying,
                            videoWidth = info?.width ?: 0,
                            videoHeight = info?.height ?: 0,
                        ),
                    )
                }
            }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPipModeState.value = isInPictureInPictureMode
        if (!isInPictureInPictureMode) {
            // 用户点击 PiP 窗口关闭 ×：系统先触发 ON_STOP 进入 CREATED 再回调本方法，立即 finish 防僵尸任务滞留
            if (lifecycle.currentState == Lifecycle.State.CREATED) {
                finish()
            } else {
                hideSystemBars()
            }
        }
    }

    private fun isActivelyPlayingForPip(paused: Boolean, status: PlaybackStatus): Boolean =
        !paused && (status == PlaybackStatus.PLAYING || status == PlaybackStatus.READY || status == PlaybackStatus.LOADING)

    private fun buildPipParams(
        isPlaying: Boolean,
        videoWidth: Int,
        videoHeight: Int,
    ): PictureInPictureParams {
        val (clampedW, clampedH) = clampPipAspectRatio(videoWidth, videoHeight)
        val toggleIntent = Intent(ACTION_PIP_TOGGLE_PLAY_PAUSE).setPackage(packageName)
        val pendingIntent = PendingIntent.getBroadcast(
            this,
            PIP_ACTION_REQUEST_CODE,
            toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val iconRes = if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val actionTitle = getString(if (isPlaying) R.string.pip_action_pause else R.string.pip_action_play)
        val action = RemoteAction(
            Icon.createWithResource(this, iconRes),
            actionTitle,
            actionTitle,
            pendingIntent,
        )
        return PictureInPictureParams.Builder()
            .setAspectRatio(Rational(clampedW, clampedH))
            .setActions(listOf(action))
            .apply {
                videoSourceRectHint?.takeIf { !it.isEmpty }?.let { setSourceRectHint(it) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setAutoEnterEnabled(
                        shouldAutoEnterPip(
                            isTv = applicationContext.isTvDevice(),
                            isFinishing = isFinishing,
                            isPlaying = isPlaying,
                        ),
                    )
                    setSeamlessResizeEnabled(true)
                }
            }
            .build()
    }

    private fun updatePipParams(
        isPlaying: Boolean,
        videoWidth: Int,
        videoHeight: Int,
    ) {
        if (isFinishing || isDestroyed) return
        runCatching {
            setPictureInPictureParams(buildPipParams(isPlaying, videoWidth, videoHeight))
        }
    }

    override fun onDestroy() {
        ActivePlayerHostCoordinator.releaseHost(hostId)
        hardwareKeyHandler = null
        if (pipActionReceiverRegistered) {
            pipActionReceiverRegistered = false
            runCatching { unregisterReceiver(pipActionReceiver) }
        }
        if (::sessionViewModel.isInitialized) {
            sessionViewModel.onQueueSelectionCommitted = null
            sessionViewModel.onRequestExitFromMediaStop = null
            sessionViewModel.awaitPreviousHostRelease = null
            sessionViewModel.onTerminalPlaybackCompleted = null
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
        private const val ACTION_PIP_TOGGLE_PLAY_PAUSE =
            "${BuildConfig.APPLICATION_ID}.action.PIP_TOGGLE_PLAY_PAUSE"
        private const val PIP_ACTION_REQUEST_CODE = 0x5576
        private const val EXTRA_URL = "url"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_CONTENT_URI = "content_uri"
        private const val EXTRA_MEDIA_KEY = "media_key"
        private const val EXTRA_SOURCE_KIND = "source_kind"
        private const val EXTRA_PROVIDER_ID = "provider_id"
        private const val EXTRA_FILE_SIZE_BYTES = "file_size_bytes"
        private const val EXTRA_PLAYBACK_QUEUE_TOKEN = "playback_queue_token"
        private const val EXTRA_META_EXTERNAL_IDS = "meta_external_ids"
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
                    if (bag.externalIds.isNotEmpty()) {
                        val encoded = ArrayList<String>(bag.externalIds.size)
                        bag.externalIds.forEach { (k, v) ->
                            if (k.isNotBlank() && v.isNotBlank()) encoded += "${k.trim()}=${v.trim()}"
                        }
                        if (encoded.isNotEmpty()) {
                            putStringArrayListExtra(EXTRA_META_EXTERNAL_IDS, encoded)
                        }
                    }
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
            val externalIds = LinkedHashMap<String, String>()
            intent.getStringArrayListExtra(EXTRA_META_EXTERNAL_IDS)?.forEach { entry ->
                val sep = entry.indexOf('=')
                if (sep > 0 && sep < entry.lastIndex) {
                    val key = entry.substring(0, sep).trim()
                    val value = entry.substring(sep + 1).trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) {
                        externalIds[key] = value
                    }
                }
            }
            val seriesTitle = intent.getStringExtra(EXTRA_META_SERIES_TITLE)?.takeIf { it.isNotBlank() }
            val episodeNumber = intent.getIntExtra(EXTRA_META_EPISODE_NUMBER, -1).takeIf { it > 0 }
            val episodeOffset = if (intent.hasExtra(EXTRA_META_EPISODE_OFFSET)) {
                intent.getIntExtra(EXTRA_META_EPISODE_OFFSET, 0)
            } else null
            if (
                externalIds.isEmpty() &&
                seriesTitle == null &&
                episodeNumber == null &&
                episodeOffset == null
            ) {
                return null
            }
            return PlaybackMetadataBag(
                externalIds = externalIds,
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
    playback = playback,
    subtitle = subtitle,
    logging = logging,
    recordPlaybackHistory = appearance.recordPlaybackHistory,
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
