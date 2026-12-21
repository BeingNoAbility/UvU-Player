package io.github.beingnoability.uvuplayer.app

import android.app.Application
import io.github.beingnoability.uvuplayer.core.network.AppHttpTlsRuntime
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.platform.AndroidAppLogger
import io.github.beingnoability.uvuplayer.platform.LogLevel
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.PlaybackThumbnailStoreProvider
import io.github.beingnoability.uvuplayer.ui.player.PlaybackTempFileSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class UvUApplication : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        val appContext = applicationContext
        val settingsRepo = SettingsRepositoryProvider.get(appContext)
        val appLogger = AndroidAppLogger.get(appContext)

        PlayerExtensionHost.discoverAndRegister(classLoader)

        appScope.launch {
            var lastAllowTlsInsecure: Boolean? = null
            settingsRepo.state.collect { settings ->
                appLogger.setDirectory(if (settings.enableLogs) settings.logDirUri else null)
                val level = runCatching {
                    LogLevel.valueOf(settings.appLogLevel.uppercase())
                }.getOrDefault(LogLevel.INFO)
                appLogger.setAppLogLevel(level)

                if (lastAllowTlsInsecure != settings.allowTlsInsecure) {
                    lastAllowTlsInsecure = settings.allowTlsInsecure
                    AppHttpTlsRuntime.setAllowInsecure(settings.allowTlsInsecure)
                    PlayerExtensionHost.notifyTlsPolicyChanged(settings.allowTlsInsecure)
                }
            }
        }

        appScope.launch {
            PlaybackTempFileSession.clearInactiveCache(appContext.cacheDir)
            runCatching {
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
        PlayerExtensionHost.notifyTrimMemory(level)
    }
}
