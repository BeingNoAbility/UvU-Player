package io.github.beingnoability.uvuplayer.extension

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.security.SecretStorage
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.ServiceConfigurationError
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

const val PREFIX_HASH_MAX_BYTES: Long = 16L * 1024L * 1024L

private val EXTENSION_SAFE_HTTP_HEADERS = setOf(
    "user-agent",
    "accept",
    "accept-language",
    "accept-encoding",
    "range",
)

/**
 * 过滤传递给扩展插件的 HTTP 请求头，仅放行无凭证白名单头，
 * 彻底屏蔽 Authorization / Proxy-Authorization / Cookie / X-API-Key / 媒体服务器 Token 等凭据头。
 */
fun sanitizeExtensionHttpHeaders(headers: Map<String, String>): Map<String, String> {
    if (headers.isEmpty()) return emptyMap()
    val filtered = LinkedHashMap<String, String>()
    for ((rawKey, value) in headers) {
        if (rawKey.trim().lowercase() in EXTENSION_SAFE_HTTP_HEADERS) {
            filtered[rawKey] = value
        }
    }
    return filtered
}

enum class ExtensionSourceKind {
    LOCAL,
    CONTENT_URI,
    WEBDAV,
    SMB,
    EXTERNAL_INTENT,
}

/** 元数据来源四档严格仲裁等级：USER_MANUAL_BINDING > EXTERNAL_PLUGIN_METADATA > FILE_PREFIX_HASH > FILENAME_PATTERN。 */
enum class MediaMetadataPriorityTier(val rank: Int) {
    USER_MANUAL_BINDING(4),
    EXTERNAL_PLUGIN_METADATA(3),
    FILE_PREFIX_HASH(2),
    FILENAME_PATTERN(1),
}

/**
 * 开放结构化播放元数据袋（由来源插件或外部扩展携带，核心不引入媒体服务器/刮削库模型）。
 */
data class PlaybackMetadataBag(
    val tmdbId: Long? = null,
    val bangumiSubjectId: Long? = null,
    val seriesTitle: String? = null,
    val episodeNumber: Int? = null,
    val episodeOffset: Int? = null,
    val sourceProviderId: String? = null,
) {
    val hasStructuredIdentifiers: Boolean
        get() = (tmdbId != null && tmdbId > 0L) || (bangumiSubjectId != null && bangumiSubjectId > 0L)

    override fun toString(): String =
        "PlaybackMetadataBag(hasTmdbId=${tmdbId != null && tmdbId > 0L}, " +
            "hasBangumiSubjectId=${bangumiSubjectId != null && bangumiSubjectId > 0L}, " +
            "hasSeriesTitle=${!seriesTitle.isNullOrBlank()}, episodeNumber=$episodeNumber, " +
            "episodeOffset=$episodeOffset, sourceProviderId=$sourceProviderId)"
}

data class MediaPrefixHashResult(
    val sizeBytes: Long,
    val prefixMd5Hex: String,
)

/**
 * 传递给插件的标准化媒体上下文，仅包含定位与流式哈希回调，不含海报墙或账号密码。
 */
data class MediaPlaybackContext(
    val mediaKey: String,
    val fileName: String,
    val urlOrPath: String,
    val stableRemoteKey: String? = null,
    val sourceKind: ExtensionSourceKind,
    val fileSizeBytes: Long? = null,
    val contentUri: String? = null,
    val httpHeaders: Map<String, String> = emptyMap(),
    val sourceProviderId: String? = null,
    val metadataBag: PlaybackMetadataBag = PlaybackMetadataBag(sourceProviderId = sourceProviderId),
    val logicalPath: String = "",
    val siblingFileNames: List<String> = emptyList(),
    val computePrefixMd5AndSize: suspend (maxBytes: Long) -> MediaPrefixHashResult? = { null },
    val loadSiblingSidecar: suspend (suffixes: List<String>, maxBytes: Long) -> ByteArray? = { _, _ -> null },
) {
    override fun toString(): String =
        "MediaPlaybackContext(mediaKey=$mediaKey, fileName=$fileName, urlOrPath=<redacted>, " +
            "stableRemoteKey=$stableRemoteKey, sourceKind=$sourceKind, sourceProviderId=$sourceProviderId, " +
            "fileSizeBytes=$fileSizeBytes, contentUri=${if (contentUri == null) "null" else "<redacted>"}, " +
            "httpHeaders=<redacted>, metadataBag=$metadataBag, logicalPath=<redacted>, siblingCount=${siblingFileNames.size})"
}

/**
 * 低频播放状态快照（与高频 positionMs: StateFlow<Long> 严格分离，避免重组风暴）。
 */
data class PlaybackStatusSnapshot(
    val isPlaying: Boolean = false,
    val isPaused: Boolean = true,
    val isBuffering: Boolean = false,
    val durationMs: Long = 0L,
    val speed: Float = 1.0f,
)

data class ExtensionHostServices(
    val appContext: Context,
    val storage: Storage,
    val secretStorage: SecretStorage,
    val appFilesDir: File,
    val httpClientProvider: ExtensionHttpClientProvider = ExtensionHttpTlsRuntime,
)

enum class ExtensionActionIcon {
    SUBTITLES,
    DANMAKU,
    TUNE,
    COMMENT,
    EXTENSION,
}

/**
 * 声明式控制栏扩展操作描述符，由宿主在 TV/手机顶栏按可用宽度统一渲染并自动溢出至“更多”菜单。
 */
data class ExtensionControlAction(
    val actionId: String,
    val label: String,
    val icon: ExtensionActionIcon,
    val active: Boolean = false,
    val highlighted: Boolean = false,
    val enabled: Boolean = true,
    val opensSideDrawer: Boolean = false,
    val shortLabel: String = label,
    val onClick: () -> Unit,
)

private val DEFAULT_FALSE_STATE_FLOW: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
private val DEFAULT_EMPTY_CONTROL_ACTIONS_FLOW: StateFlow<List<ExtensionControlAction>> =
    MutableStateFlow<List<ExtensionControlAction>>(emptyList()).asStateFlow()
private val DEFAULT_EMPTY_STRING_LIST_FLOW: StateFlow<List<String>> =
    MutableStateFlow<List<String>>(emptyList()).asStateFlow()
private val DEFAULT_FULL_BRIGHTNESS_FLOW: StateFlow<Float> =
    MutableStateFlow(1.0f).asStateFlow()

interface ExtensionPlayerSession {
    val context: Context
    val media: MediaPlaybackContext
    /** 高频播放进度流（毫秒），禁止并入 PlaybackStatusSnapshot。 */
    val positionMs: StateFlow<Long>
    /** 低频状态快照流。 */
    val playbackState: StateFlow<PlaybackStatusSnapshot>
    /** Seek 跳转完成事件流（新位置毫秒）。 */
    val seekEvents: Flow<Long>
    /** 同目录兄弟文件名异步更新流（每集独立创建，严禁跨集复用）。 */
    val siblingFileNamesFlow: StateFlow<List<String>>
        get() = DEFAULT_EMPTY_STRING_LIST_FLOW
    /** 叠加层亮度缩放系数流（用于 HDR 压暗实时合成，1.0f 表示不压暗）。 */
    val overlayBrightness: StateFlow<Float>
        get() = DEFAULT_FULL_BRIGHTNESS_FLOW
    val isTvDevice: Boolean
    fun seekTo(targetPositionMs: Long)
    fun showToast(message: String)
    /** 委托宿主拉起系统本地文件选择器（已含 ActivityNotFoundException 兜底）。 */
    fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit)
}

interface ExtensionSessionController {
    /** 视频表面之上的叠加层（如弹幕层）；禁止改变下层 SurfaceView 合成策略。 */
    @Composable
    fun VideoOverlayContent(modifier: Modifier)

    /** 竖屏详情/评论区扩展槽。 */
    val hasPortraitCompanion: StateFlow<Boolean>

    /** 竖屏伴生面板当前是否处于折叠态（默认 false 即展开）。 */
    val isPortraitCompanionCollapsed: StateFlow<Boolean>
        get() = DEFAULT_FALSE_STATE_FLOW

    /** 供宿主在同场播放切集或单次切核重播时保留用户当前的竖屏折叠状态。 */
    fun restorePortraitCompanionCollapsed(collapsed: Boolean) {}

    @Composable
    fun PortraitCompanionContent(modifier: Modifier)

    /** 横屏/TV 右侧抽屉扩展槽（大字评论区等）。 */
    val hasSideDrawer: StateFlow<Boolean>

    @Composable
    fun SideDrawerContent(
        isTv: Boolean,
        onClose: () -> Unit,
        modifier: Modifier,
    )

    /** 声明式控制栏扩展动作（宿主据此统一布局并在窄屏/TV 超额时自动折叠到“更多”菜单）。 */
    val controlActions: StateFlow<List<ExtensionControlAction>>
        get() = DEFAULT_EMPTY_CONTROL_ACTIONS_FLOW

    /** 插件会话内部是否存在打开的弹窗/覆盖层（宿主据此抑制自动隐藏、TV 抢焦与预测返回）。 */
    val hasActiveModal: StateFlow<Boolean>
        get() = DEFAULT_FALSE_STATE_FLOW

    /** 返回键/关闭顶层覆盖层请求；若插件关闭了自身弹窗则消费并返回 true。 */
    fun requestCloseModal(): Boolean = false

    /** 会话级弹窗/面板槽（手动搜番弹窗、弹幕快捷调整抽屉等）。 */
    @Composable
    fun OverlayDialogsContent()

    fun onKeyEvent(keyCode: Int): Boolean = false
    fun release()
}

/** 扩展插件向宿主「存储、诊断与关于」注册的缓存桶描述符。 */
data class ExtensionCacheBucket(
    val id: String,
    val title: String,
    val subtitle: String,
    val includeInClearAll: Boolean = true,
    val requiresConfirm: Boolean = false,
    val computeSizeBytes: suspend () -> Long,
    val clear: suspend () -> Unit,
)

interface PlayerExtension {
    val id: String
    val displayName: String

    suspend fun initialize(services: ExtensionHostServices) {}
    fun onTrimMemory(level: Int) {}
    fun onMediaHistoryRemoved(mediaKey: String) {}
    fun onMediaHistoryCleared() {}
    fun storageCacheBuckets(): List<ExtensionCacheBucket> = emptyList()

    fun createSession(session: ExtensionPlayerSession): ExtensionSessionController

    @Composable
    fun SettingsSectionContent(
        isTv: Boolean,
        showMessage: (String) -> Unit,
    )
}

/**
 * 纯净播放器宿主对外暴露的扩展注册中心。
 * `:player-core` 编译期不依赖任何具体插件实现；未注册插件时播放器可完整独立运行。
 */
object PlayerExtensionHost {
    private val extensionsList = CopyOnWriteArrayList<PlayerExtension>()
    private val _extensions = MutableStateFlow<List<PlayerExtension>>(emptyList())
    val extensions: StateFlow<List<PlayerExtension>> = _extensions.asStateFlow()

    private val initMutex = Mutex()
    private val initializedIds = ConcurrentHashMap.newKeySet<String>()
    private val _initialized = MutableStateFlow(false)
    val initialized: StateFlow<Boolean> = _initialized.asStateFlow()

    @Volatile
    private var initializedServices: ExtensionHostServices? = null

    private const val MAX_CONSECUTIVE_DISCOVERY_FAILURES = 8

    fun registerIfAbsent(extension: PlayerExtension): Boolean {
        synchronized(this) {
            if (extensionsList.any { it.id == extension.id }) return false
            extensionsList.add(extension)
            _extensions.value = extensionsList.toList()
            return true
        }
    }

    fun register(extension: PlayerExtension) {
        registerIfAbsent(extension)
    }

    /**
     * 通过标准 [ServiceLoader] 从 `META-INF/services/...PlayerExtension` 发现并注册插件，
     * 使 `:androidApp` 宿主与 `:plugin-anime` 保持零编译期耦合。
     *
     * 仅捕获 [ServiceConfigurationError]、[LinkageError] 与普通 [Exception]，放行 `VirtualMachineError`；
     * 若 `hasNext()`/`next()` 连续失败达到阈值（8 次）即熔断退出，避免损坏类路径触发死循环。
     */
    fun discoverAndRegister(
        classLoader: ClassLoader = PlayerExtension::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
        onError: ((Throwable) -> Unit)? = null,
    ): List<PlayerExtension> {
        val iterator = try {
            ServiceLoader.load(PlayerExtension::class.java, classLoader).iterator()
        } catch (e: ServiceConfigurationError) {
            onError?.invoke(e)
            return emptyList()
        } catch (e: LinkageError) {
            onError?.invoke(e)
            return emptyList()
        } catch (e: Exception) {
            onError?.invoke(e)
            return emptyList()
        }
        return discoverFromIterator(iterator, onError)
    }

    internal fun discoverFromIterator(
        iterator: Iterator<PlayerExtension>,
        onError: ((Throwable) -> Unit)? = null,
    ): List<PlayerExtension> {
        val discovered = mutableListOf<PlayerExtension>()
        var consecutiveFailures = 0
        while (true) {
            val ext = try {
                if (!iterator.hasNext()) break
                iterator.next()
            } catch (e: ServiceConfigurationError) {
                consecutiveFailures++
                onError?.invoke(e)
                if (consecutiveFailures >= MAX_CONSECUTIVE_DISCOVERY_FAILURES) break
                continue
            } catch (e: LinkageError) {
                consecutiveFailures++
                onError?.invoke(e)
                if (consecutiveFailures >= MAX_CONSECUTIVE_DISCOVERY_FAILURES) break
                continue
            } catch (e: Exception) {
                consecutiveFailures++
                onError?.invoke(e)
                if (consecutiveFailures >= MAX_CONSECUTIVE_DISCOVERY_FAILURES) break
                continue
            }
            consecutiveFailures = 0
            if (registerIfAbsent(ext)) {
                discovered += ext
            }
        }
        return discovered
    }

    fun unregister(id: String) {
        synchronized(this) {
            extensionsList.removeAll { it.id == id }
            initializedIds.remove(id)
            _extensions.value = extensionsList.toList()
        }
    }

    suspend fun initializeAll(services: ExtensionHostServices) {
        initMutex.withLock {
            initializeLocked(services)
        }
    }

    /** 确保所有已注册扩展至少完成一次幂等初始化；若已有新动态注册扩展则仅补初始化新增项。 */
    suspend fun ensureInitialized(servicesProvider: () -> ExtensionHostServices) {
        initMutex.withLock {
            val snapshot = extensionsList.toList()
            if (_initialized.value && snapshot.all { it.id in initializedIds }) return
            val services = initializedServices ?: servicesProvider()
            initializeLocked(services, snapshot)
        }
    }

    private suspend fun initializeLocked(
        services: ExtensionHostServices,
        snapshot: List<PlayerExtension> = extensionsList.toList(),
    ) {
        initializedServices = services
        for (ext in snapshot) {
            if (ext.id in initializedIds) continue
            runSuspendCatching { ext.initialize(services) }.onSuccess {
                initializedIds.add(ext.id)
            }
        }
        _initialized.value = true
    }

    internal fun resetInitializationForTest() {
        initializedIds.clear()
        initializedServices = null
        _initialized.value = false
    }

    /** 返回全部已注册插件声明的存储缓存桶（先幂等确保插件完成初始化，避免设置页先于 Application 初始化读取空值）。 */
    suspend fun allStorageCacheBuckets(context: Context): List<ExtensionCacheBucket> {
        val appContext = context.applicationContext
        ensureInitialized { SettingsRepositoryProvider.extensionHostServices(appContext) }
        return extensionsList.flatMap { ext ->
            runCatching { ext.storageCacheBuckets() }.getOrDefault(emptyList())
        }
    }

    fun notifyTrimMemory(level: Int) {
        for (ext in extensionsList) {
            runCatching { ext.onTrimMemory(level) }
        }
    }

    fun notifyMediaHistoryRemoved(mediaKey: String) {
        for (ext in extensionsList) {
            runCatching { ext.onMediaHistoryRemoved(mediaKey) }
        }
    }

    fun notifyMediaHistoryCleared() {
        for (ext in extensionsList) {
            runCatching { ext.onMediaHistoryCleared() }
        }
    }
}
