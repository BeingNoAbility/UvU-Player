package io.github.beingnoability.uvuplayer.domain

import android.content.Context
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.platform.publishAndroidImage
import io.github.beingnoability.uvuplayer.core.security.AndroidCredentialCipher
import io.github.beingnoability.uvuplayer.core.security.EncryptedSecretStorage
import io.github.beingnoability.uvuplayer.core.security.SecretStorage
import io.github.beingnoability.uvuplayer.extension.ExtensionHostServices
import io.github.beingnoability.uvuplayer.extension.ExtensionHttpTlsRuntime
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.platform.AndroidStorage
import io.github.beingnoability.uvuplayer.platform.isTvDevice
import io.github.beingnoability.uvuplayer.ui.local.hasOpenDocumentHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

object SettingsRepositoryProvider {

    @Volatile
    private var instance: SettingsRepositoryImpl? = null
    @Volatile
    private var sharedStorage: Storage? = null
    @Volatile
    private var sharedSecretStorage: SecretStorage? = null
    @Volatile
    private var sharedProxyFlow: StateFlow<String>? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    init {
        PlayerExtensionHost.configureDefaultServicesProvider { ctx -> extensionHostServices(ctx) }
    }

    fun storage(context: Context): Storage {
        val existing = sharedStorage
        if (existing != null) return existing
        return synchronized(this) {
            sharedStorage ?: AndroidStorage(context.applicationContext).also { sharedStorage = it }
        }
    }

    fun secretStorage(context: Context): SecretStorage {
        val existing = sharedSecretStorage
        if (existing != null) return existing
        return synchronized(this) {
            sharedSecretStorage ?: EncryptedSecretStorage(
                storage(context),
                AndroidCredentialCipher(),
            ).also { sharedSecretStorage = it }
        }
    }

    fun get(context: Context): SettingsRepositoryImpl =
        instance ?: synchronized(this) {
            instance ?: run {
                val app = context.applicationContext
                // TV 固件常报 UI_MODE_NIGHT_NO，首次安装默认 DARK；手机默认 SYSTEM 跟随系统深浅色
                val defaultThemeMode = if (app.isTvDevice()) ThemeMode.DARK else ThemeMode.SYSTEM
                SettingsRepositoryImpl(storage(app), scope, defaultThemeMode = defaultThemeMode)
            }.also { instance = it }
        }

    private fun sharedPluginProxyFlow(context: Context): StateFlow<String> {
        val existing = sharedProxyFlow
        if (existing != null) return existing
        return synchronized(this) {
            sharedProxyFlow ?: run {
                val repo = get(context)
                val initial = repo.state.value.appearance.normalizedPluginProxyUrl().orEmpty()
                repo.state
                    .map { it.appearance.normalizedPluginProxyUrl().orEmpty() }
                    .stateIn(scope, SharingStarted.Eagerly, initial)
            }.also { sharedProxyFlow = it }
        }
    }

    fun extensionHostServices(context: Context): ExtensionHostServices {
        val app = context.applicationContext
        return ExtensionHostServices(
            appContext = app,
            storage = storage(app),
            secretStorage = secretStorage(app),
            appFilesDir = app.filesDir,
            httpClientProvider = ExtensionHttpTlsRuntime,
            isTvDevice = app.isTvDevice(),
            hasDocumentPicker = { hasOpenDocumentHandler(app) },
            publishImage = { displayName, mimeType, openInput ->
                publishAndroidImage(app, displayName, mimeType, openInput)
            },
            sharedProxyUrlFlow = sharedPluginProxyFlow(app),
        )
    }
}
