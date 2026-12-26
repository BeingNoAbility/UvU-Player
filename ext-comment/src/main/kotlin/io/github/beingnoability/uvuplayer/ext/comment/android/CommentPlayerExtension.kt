package io.github.beingnoability.uvuplayer.ext.comment.android

import android.content.ComponentCallbacks2
import android.content.Context
import androidx.compose.runtime.Composable
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.comment.android.ui.CommentSettingsSection
import io.github.beingnoability.uvuplayer.extension.ExtensionBackupData
import io.github.beingnoability.uvuplayer.extension.ExtensionCacheBucket
import io.github.beingnoability.uvuplayer.extension.ExtensionHostServices
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionPortraitCompanionHint
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * 通用评论扩展宿主（`id = "uvu.ext.comment"`，零具体平台编译依赖）：
 * - 通过 `ServiceLoader<CommentSourceFactory>` 发现全部评论源，严格按 `SINGLE_ACTIVE` 单活运行（零后台预拉其他源）；
 * - 持有托管式 `SafeCommentImagePipeline`（强制 HTTPS + 防私网/回环 SSRF + 16 KiB 流式读取）；
 * - 托管按 `(sourceId, mediaCacheKey)` 隔离的绑定仓储与域级 `MANUAL_EMPTY` 哨兵（Tier-1 零 HTTP 短路）；
 * - 支持冷启 `<= 400ms` 复用 `SessionSignalBus` 线索、未命中单次反救、`CompletableDeferred` 共享在途归属等待。
 */
class CommentPlayerExtension : PlayerExtension {
    override val id: String = EXTENSION_ID
    override val displayName: String = "Comments"
    override val shortDisplayName: String = "Comments"
    override val priority: Int = 20

    override fun resolveDisplayName(context: Context): String =
        context.localizedStringOrFallback(R.string.cm_ext_display_name, displayName)

    override fun resolveShortDisplayName(context: Context): String =
        context.localizedStringOrFallback(R.string.cm_ext_short_name, shortDisplayName)

    override fun initialPortraitCompanionHint(isTvDevice: Boolean): ExtensionPortraitCompanionHint {
        if (isTvDevice) return ExtensionPortraitCompanionHint.NONE
        val store = settingsStore ?: return ExtensionPortraitCompanionHint.NONE
        val reg = sourceRegistry ?: return ExtensionPortraitCompanionHint.NONE
        val settings = store.state.value
        if (!settings.featureEnabled || reg.resolveDefaultSource(settings) == null) {
            return ExtensionPortraitCompanionHint.NONE
        }
        return if (settings.portraitCommentsDefaultExpanded) {
            ExtensionPortraitCompanionHint.EXPANDED
        } else {
            ExtensionPortraitCompanionHint.COLLAPSED
        }
    }

    internal companion object {
        const val EXTENSION_ID = "uvu.ext.comment"
        val extScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val initMutex = Mutex()

        @Volatile var hostServices: ExtensionHostServices? = null
        @Volatile var settingsStore: CommentExtensionSettingsStore? = null
        @Volatile var cacheKvFile: FileCommentKeyValueStore? = null
        @Volatile var bindingStore: CommentBindingStore? = null
        @Volatile var sourceRegistry: CommentSourceRegistry? = null
        @Volatile var imagePipeline: SafeCommentImagePipeline? = null
    }

    override suspend fun initialize(services: ExtensionHostServices) {
        hostServices = services
        initMutex.withLock {
            val store = settingsStore ?: CommentExtensionSettingsStore(services.storage, extScope).also {
                settingsStore = it
            }
            store.ensureLoaded()
            if (cacheKvFile == null) {
                val kv = FileCommentKeyValueStore(File(services.appFilesDir, "comment_bindings.json"))
                cacheKvFile = kv
                bindingStore = CommentBindingStore(kv)
            }
            if (imagePipeline == null) {
                imagePipeline = SafeCommentImagePipeline(
                    httpClientProvider = services.httpClientProvider,
                    sharedProxyProvider = { services.sharedProxyUrlFlow.value.takeIf { it.isNotBlank() } },
                )
            }
            if (sourceRegistry == null) {
                val reg = CommentSourceRegistry(services, services.sharedProxyUrlFlow)
                reg.hydrateAllSourceSettings()
                sourceRegistry = reg
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            extScope.launch { imagePipeline?.clearAllMemoryCaches() }
        }
    }

    override fun onMediaHistoryRemoved(mediaKey: String) {
        extScope.launch { bindingStore?.onMediaHistoryRemoved(mediaKey) }
    }

    override fun onMediaHistoryCleared() {
        extScope.launch {
            cacheKvFile?.clearAll()
            sourceRegistry?.clearAllSourceMemoryCaches()
        }
    }

    override fun storageCacheBuckets(context: Context): List<ExtensionCacheBucket> = listOf(
        ExtensionCacheBucket(
            id = "comment_cache",
            title = context.localizedStringOrFallback(R.string.cm_cache_bucket_title, "Comment Match & Image Cache"),
            subtitle = context.localizedStringOrFallback(
                R.string.cm_cache_bucket_subtitle,
                "Comment subject bindings and in-memory image cache",
            ),
            includeInClearAll = true,
            requiresConfirm = true,
            computeSizeBytes = { cacheKvFile?.sizeBytes() ?: 0L },
            clear = {
                cacheKvFile?.clearAll()
                sourceRegistry?.clearAllSourceMemoryCaches()
                imagePipeline?.clearAllMemoryCaches()
            },
        ),
    )

    override suspend fun exportBackupData(includeSecrets: Boolean): ExtensionBackupData? {
        val store = settingsStore ?: return null
        val bindings = bindingStore ?: return null
        val registry = sourceRegistry ?: return null
        return registry.exportBackupData(store, bindings, includeSecrets)
    }

    override suspend fun importBackupData(data: ExtensionBackupData, includeSecrets: Boolean) {
        val store = settingsStore ?: return
        val bindings = bindingStore ?: return
        val registry = sourceRegistry ?: return
        registry.importBackupData(store, bindings, data, includeSecrets)
    }

    override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController {
        val store = requireNotNull(settingsStore) { "CommentPlayerExtension not initialized" }
        val bindings = requireNotNull(bindingStore)
        val registry = requireNotNull(sourceRegistry)
        val pipeline = requireNotNull(imagePipeline)
        val services = requireNotNull(hostServices)
        return CommentSessionController(
            session = session,
            settingsStore = store,
            bindingStore = bindings,
            sourceRegistry = registry,
            imagePipeline = pipeline,
            publishImage = services.publishImage,
        )
    }

    @Composable
    override fun SettingsSectionContent(
        isTv: Boolean,
        showMessage: (String) -> Unit,
    ) {
        val store = settingsStore ?: return
        val registry = sourceRegistry ?: return
        CommentSettingsSection(
            settingsStore = store,
            sourceRegistry = registry,
            isTv = isTv,
            showMessage = showMessage,
        )
    }
}
