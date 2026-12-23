package io.github.beingnoability.uvuplayer.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.platform.wrapAppLocaleContext
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.platform.AndroidAppLogger
import io.github.beingnoability.uvuplayer.platform.wrapTvNormalizedDensityContext
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.UvuDatabaseProvider
import io.github.beingnoability.uvuplayer.ui.App
import io.github.beingnoability.uvuplayer.ui.AppBuildInfo
import io.github.beingnoability.uvuplayer.ui.AppDependencies
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private lateinit var mainScope: CoroutineScope
    private var initialExternalIntentConsumed: Boolean = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase.wrapAppLocaleContext().wrapTvNormalizedDensityContext())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialExternalIntentConsumed =
            savedInstanceState?.getBoolean(STATE_INITIAL_EXTERNAL_INTENT_CONSUMED, false) == true
        enableEdgeToEdge()
        mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        val appContext = applicationContext
        val settingsRepo = SettingsRepositoryProvider.get(appContext)
        val playbackRepo = PlaybackRecordRepositoryImpl.get(appContext)
        val appLogger = AndroidAppLogger.get(appContext)

        // 异步 IO 预热数据库，避免在主线程 onCreate 同步打开 SQLite 文件
        mainScope.launch(Dispatchers.IO) {
            runCatching { UvuDatabaseProvider.withDatabase(appContext) {} }
        }

        val dependencies = AppDependencies(
            settingsRepository = settingsRepo,
            playbackRepository = playbackRepo,
            appLogger = appLogger,
            buildInfo = AppBuildInfo(
                versionName = BuildConfig.VERSION_NAME,
                versionCode = BuildConfig.VERSION_CODE,
                flavor = if (BuildConfig.PURE_PLAYER) "pure" else "full",
            ),
        )

        if (!initialExternalIntentConsumed) {
            if (consumeExternalPlaybackIntent(intent)) {
                initialExternalIntentConsumed = true
            }
        }

        setContent {
            App(
                dependencies = dependencies,
                onPlay = { media ->
                    startActivity(PlayerActivity.newIntent(this@MainActivity, media))
                },
                onExitApp = { finishAffinity() },
            )
        }
    }

    override fun onStop() {
        super.onStop()
        io.github.beingnoability.uvuplayer.ui.browser.FolderCoverRepositoryProvider.getIfInitialized()?.cancelActiveProbes()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_INITIAL_EXTERNAL_INTENT_CONSUMED, initialExternalIntentConsumed)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (consumeExternalPlaybackIntent(intent)) {
            initialExternalIntentConsumed = true
        } else {
            setIntent(intent)
        }
    }

    private fun consumeExternalPlaybackIntent(targetIntent: Intent?): Boolean {
        if (targetIntent == null) return false
        if (targetIntent.getBooleanExtra(EXTRA_EXTERNAL_INTENT_CONSUMED, false)) return false
        if (targetIntent.action != Intent.ACTION_VIEW && targetIntent.action != Intent.ACTION_SEND) {
            return false
        }
        // 标记并立刻清空已消费的外部拉起 Intent，防止旋转/重建或返回首页后重复拉起播放器
        targetIntent.putExtra(EXTRA_EXTERNAL_INTENT_CONSUMED, true)
        setIntent(Intent(this, MainActivity::class.java))
        mainScope.launch {
            val resolved = withContext(Dispatchers.IO) { resolvePlayFromIntent(targetIntent) }
            if (resolved != null) {
                val (url, title, contentUri) = resolved
                startActivity(
                    PlayerActivity.newIntent(
                        context = this@MainActivity,
                        PlayableMedia(
                            url = url,
                            title = title,
                            sourceKind = MediaSourceKind.EXTERNAL,
                            contentUri = contentUri,
                            mediaKey = MediaKeys.external(contentUri ?: url),
                        ),
                    ),
                )
            }
        }
        return true
    }

    override fun onDestroy() {
        if (::mainScope.isInitialized) mainScope.cancel()
        super.onDestroy()
    }

    private fun resolvePlayFromIntent(intent: Intent): Triple<String, String, String?>? {
        val uri: Uri = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data ?: return null
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM) ?: return null
            }
            else -> return null
        }
        val parts = ExternalPlaybackUriParts(
            scheme = uri.scheme,
            rawUri = uri.toString(),
            path = uri.path,
            lastPathSegment = uri.lastPathSegment,
            encodedUserInfo = uri.encodedUserInfo,
        )
        val displayName = if (uri.scheme.equals("content", ignoreCase = true)) {
            resolveDisplayName(uri)
        } else {
            ""
        }
        val target = resolveExternalPlaybackTarget(parts, displayName) ?: return null
        return Triple(target.url, target.title, target.contentUri)
    }

    private fun resolveDisplayName(uri: Uri): String = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else ""
        } ?: ""
    }.getOrDefault("")

    private companion object {
        const val EXTRA_EXTERNAL_INTENT_CONSUMED = "uvu_external_intent_consumed"
        const val STATE_INITIAL_EXTERNAL_INTENT_CONSUMED = "state_initial_external_intent_consumed"
    }
}
