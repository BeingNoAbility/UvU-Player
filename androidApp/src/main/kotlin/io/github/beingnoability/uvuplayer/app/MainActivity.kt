package io.github.beingnoability.uvuplayer.app

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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

class MainActivity : ComponentActivity() {

    private lateinit var mainScope: CoroutineScope

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase.wrapAppLocaleContext().wrapTvNormalizedDensityContext())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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

    override fun onDestroy() {
        if (::mainScope.isInitialized) mainScope.cancel()
        super.onDestroy()
    }
}
