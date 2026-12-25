package io.github.beingnoability.uvuplayer.app

import android.app.Application
import android.content.Context
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.ExternalLaunchSessionRegistry
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.platform.AppLocaleStore
import io.github.beingnoability.uvuplayer.core.platform.wrapAppLocaleContext
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.platform.AndroidAppLogger
import io.github.beingnoability.uvuplayer.platform.CrashRingBuffer
import io.github.beingnoability.uvuplayer.platform.LogLevel
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStoreProvider
import io.github.beingnoability.uvuplayer.ui.browser.FolderCoverRepositoryProvider
import io.github.beingnoability.uvuplayer.ui.player.PlaybackTempFileSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class UvUApplication : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base.wrapAppLocaleContext())
    }

    override fun onCreate() {
        super.onCreate()
        val appContext = applicationContext
        CrashRingBuffer.install(appContext)
        val systemSyncedLang = AppLocaleStore.syncFromSystemIfPresent(appContext)
        val settingsRepo = SettingsRepositoryProvider.get(appContext)
        val appLogger = AndroidAppLogger.get(appContext)

        appScope.launch {
            settingsRepo.awaitLoaded()
            if (settingsRepo.state.value.appearance.appLanguage != systemSyncedLang) {
                settingsRepo.update { it.copy(appearance = it.appearance.copy(appLanguage = systemSyncedLang)) }
            }
        }

        MediaSourceRegistry.discoverAndRegister(classLoader)
        PlayerExtensionHost.discoverAndRegister(classLoader)

        appScope.launch {
            settingsRepo.state.collect { settings ->
                val logging = settings.logging
                appLogger.setDirectory(if (logging.enableLogs) logging.logDirUri else null)
                val level = runCatching {
                    LogLevel.valueOf(logging.appLogLevel.uppercase())
                }.getOrDefault(LogLevel.INFO)
                appLogger.setAppLogLevel(level)
            }
        }

        appScope.launch {
            PlaybackTempFileSession.clearInactiveCache(appContext.cacheDir)
            ExternalLaunchSessionRegistry.clearInactiveStagingCache(appContext.cacheDir)
            runSuspendCatching {
                val allKeys = PlaybackRecordRepositoryImpl.get(appContext).listAll().map { it.media_key }
                PlaybackThumbnailStoreProvider.get(appContext).pruneOrphans(allKeys)
            }
        }

        appScope.launch {
            PlayerExtensionHost.initializeAll(
                SettingsRepositoryProvider.extensionHostServices(appContext),
            )
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        PlaybackThumbnailStoreProvider.getIfInitialized()?.clearMemoryCache()
        FolderCoverRepositoryProvider.getIfInitialized()?.trimMemory()
        PlayerExtensionHost.notifyTrimMemory(level)
    }
}
