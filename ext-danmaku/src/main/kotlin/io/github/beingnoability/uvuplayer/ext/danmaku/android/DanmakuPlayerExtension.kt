package io.github.beingnoability.uvuplayer.ext.danmaku.android

import android.content.ComponentCallbacks2
import android.content.Context
import androidx.compose.runtime.Composable
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.danmaku.MatchOriginKind
import io.github.beingnoability.uvuplayer.ext.danmaku.android.render.AndroidAtlasDanmakuEngine
import io.github.beingnoability.uvuplayer.ext.danmaku.android.ui.DanmakuSettingsSection
import io.github.beingnoability.uvuplayer.extension.ExtensionBackupData
import io.github.beingnoability.uvuplayer.extension.ExtensionCacheBucket
import io.github.beingnoability.uvuplayer.extension.ExtensionHostServices
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

sealed interface DanmakuUiMatchStatus {
    data object Idle : DanmakuUiMatchStatus
    data object Matching : DanmakuUiMatchStatus
    data class Matched(
        val sourceId: String,
        val sourceDisplayName: String,
        val originKind: MatchOriginKind,
        val seriesTitle: String,
        val itemTitle: String,
        val count: Int,
    ) : DanmakuUiMatchStatus

    data object ClearedByUser : DanmakuUiMatchStatus
    data class LowConfidence(val candidateCount: Int) : DanmakuUiMatchStatus
    data object NoMatch : DanmakuUiMatchStatus
    data class NetworkError(val detail: String) : DanmakuUiMatchStatus
    data class RateLimited(val retryAfterSec: Long?) : DanmakuUiMatchStatus
    data class AuthError(val detail: String) : DanmakuUiMatchStatus
}

/**
 * 通用弹幕扩展宿主（`id = "uvu.ext.danmaku"`，零具体平台编译依赖）：
 * - 通过 `ServiceLoader<DanmakuSourceFactory>` 发现全部弹幕源，按用户配置优先级执行 `FALLBACK_CHAIN`（本地旁挂优先级 0）；
 * - 托管按 `(sourceId, mediaKey)` 隔离的单集/目录绑定仓储与域级 `MANUAL_EMPTY` 哨兵；
 * - 命中后向 `session.signalBus` 发布只读标准线索；未命中时基于总线补充线索做一次轻量反救；
 * - 支持面板一键切源、能力自适应手动匹配弹窗、声明式源设置与自动加密备份。
 */
class DanmakuPlayerExtension : PlayerExtension {
    override val id: String = EXTENSION_ID
    override val displayName: String = "Danmaku"
    override val shortDisplayName: String = "Danmaku"
    override val priority: Int = 10

    override fun resolveDisplayName(context: Context): String =
        context.localizedStringOrFallback(R.string.dm_ext_display_name, displayName)

    override fun resolveShortDisplayName(context: Context): String =
        context.localizedStringOrFallback(R.string.dm_ext_short_name, shortDisplayName)

    internal companion object {
        const val EXTENSION_ID = "uvu.ext.danmaku"
        val extScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val initMutex = Mutex()

        @Volatile var hostServices: ExtensionHostServices? = null
        @Volatile var settingsStore: DanmakuExtensionSettingsStore? = null
        @Volatile var cacheKvFile: FileSourceKeyValueStore? = null
        @Volatile var bindingStore: DanmakuBindingStore? = null
        @Volatile var payloadCache: DanmakuPayloadCache? = null
        @Volatile var sourceRegistry: DanmakuSourceRegistry? = null
    }

    override suspend fun initialize(services: ExtensionHostServices) {
        hostServices = services
        initMutex.withLock {
            val store = settingsStore ?: DanmakuExtensionSettingsStore(services.storage, extScope).also {
                settingsStore = it
            }
            store.ensureLoaded()
            if (cacheKvFile == null) {
                val kv = FileSourceKeyValueStore(File(services.appFilesDir, "danmaku_bindings.json"))
                cacheKvFile = kv
                bindingStore = DanmakuBindingStore(kv)
            }
            if (payloadCache == null) {
                payloadCache = DanmakuPayloadCache(File(services.appFilesDir, "payload_cache"))
            }
            if (sourceRegistry == null) {
                val reg = DanmakuSourceRegistry(services, services.sharedProxyUrlFlow)
                reg.hydrateAllSourceSettings()
                sourceRegistry = reg
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            AndroidAtlasDanmakuEngine.trimAllActiveMemory()
        }
    }

    override fun onMediaHistoryRemoved(mediaKey: String) {
        extScope.launch { bindingStore?.onMediaHistoryRemoved(mediaKey) }
    }

    override fun onMediaHistoryCleared() {
        extScope.launch {
            cacheKvFile?.clearAll()
            payloadCache?.clearAll()
        }
    }

    override fun storageCacheBuckets(context: Context): List<ExtensionCacheBucket> = listOf(
        ExtensionCacheBucket(
            id = "danmaku_match_cache",
            title = context.localizedStringOrFallback(R.string.dm_cache_bucket_title, "Danmaku Match Cache"),
            subtitle = context.localizedStringOrFallback(
                R.string.dm_cache_bucket_subtitle,
                "Auto-match and manual danmaku bindings (re-matches automatically after clearing)",
            ),
            includeInClearAll = true,
            requiresConfirm = true,
            computeSizeBytes = { cacheKvFile?.sizeBytes() ?: 0L },
            clear = { cacheKvFile?.clearAll() },
        ),
        ExtensionCacheBucket(
            id = "danmaku_payload_cache",
            title = context.localizedStringOrFallback(R.string.dm_payload_cache_bucket_title, "Danmaku Offline Cache"),
            subtitle = context.localizedStringOrFallback(
                R.string.dm_payload_cache_bucket_subtitle,
                "Offline cached danmaku payloads (up to 32 MiB, auto-evicted by LRU)",
            ),
            includeInClearAll = true,
            requiresConfirm = false,
            computeSizeBytes = { payloadCache?.sizeBytes() ?: 0L },
            clear = { payloadCache?.clearAll() },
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
        val store = requireNotNull(settingsStore) { "DanmakuPlayerExtension not initialized" }
        val bindings = requireNotNull(bindingStore)
        val registry = requireNotNull(sourceRegistry)
        val services = requireNotNull(hostServices)
        return DanmakuSessionController(
            session = session,
            settingsStore = store,
            bindingStore = bindings,
            sourceRegistry = registry,
            hasDocumentPicker = services.hasDocumentPicker,
            payloadCache = payloadCache,
            persistScope = extScope,
        )
    }

    @Composable
    override fun SettingsSectionContent(
        isTv: Boolean,
        showMessage: (String) -> Unit,
    ) {
        val store = settingsStore ?: return
        val registry = sourceRegistry ?: return
        DanmakuSettingsSection(
            settingsStore = store,
            sourceRegistry = registry,
            isTv = isTv,
            showMessage = showMessage,
        )
    }
}
