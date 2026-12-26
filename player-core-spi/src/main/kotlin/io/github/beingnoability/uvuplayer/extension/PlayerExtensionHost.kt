package io.github.beingnoability.uvuplayer.extension

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.NamespacedStorage
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.security.NamespacedSecretStorage
import io.github.beingnoability.uvuplayer.core.security.SecretStorage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.InputStream
import java.util.ServiceConfigurationError
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** UvU Player 扩展 SPI 主版本号（v1.0 冻结）。 */
public const val SPI_VERSION: Int = 1

public const val MEDIA_WINDOW_MAX_BYTES: Long = 16L * 1024L * 1024L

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
public fun sanitizeExtensionHttpHeaders(headers: Map<String, String>): Map<String, String> {
    if (headers.isEmpty()) return emptyMap()
    val filtered = LinkedHashMap<String, String>()
    for ((rawKey, value) in headers) {
        if (rawKey.trim().lowercase() in EXTENSION_SAFE_HTTP_HEADERS) {
            filtered[rawKey] = value
        }
    }
    return filtered
}

private val VALID_EXTENSION_ID_REGEX = Regex("^[a-z0-9_]+(\\.[a-z0-9_-]+)+$")

/** 校验并返回规范的反向域名格式扩展 ID（如 `uvu.ext.danmaku`），拒绝冒号/路径分隔符以防前缀重叠与目录穿越。 */
public fun validateExtensionId(extensionId: String): String {
    val cleanId = extensionId.trim()
    require(VALID_EXTENSION_ID_REGEX.matches(cleanId)) {
        "extensionId must be reverse-DNS lowercase format (e.g. org.example.plugin): '$extensionId'"
    }
    return cleanId
}

/** 构造插件强制存储命名空间前缀（形如 `ext.<pluginId>:`，以扩展 ID 禁止包含的 `:` 结尾彻底消除前缀重叠）。 */
public fun extensionStorageNamespacePrefix(extensionId: String): String {
    val cleanId = validateExtensionId(extensionId)
    return "ext.$cleanId:"
}

public enum class ExtensionSourceKind {
    LOCAL,
    CONTENT_URI,
    WEBDAV,
    SMB,
    EXTERNAL_INTENT,
    CUSTOM,
}

/** 元数据来源四档严格仲裁等级：USER_MANUAL_BINDING > EXTERNAL_PLUGIN_METADATA > FILE_PREFIX_HASH > FILENAME_PATTERN。 */
public enum class MediaMetadataPriorityTier(public val rank: Int) {
    USER_MANUAL_BINDING(4),
    EXTERNAL_PLUGIN_METADATA(3),
    FILE_PREFIX_HASH(2),
    FILENAME_PATTERN(1),
}

/** 推荐的开放外部标识命名空间键常量（插件亦可自定义任意小写命名空间键）。 */
public object ExternalIdKeys {
    public const val TMDB: String = "tmdb"
    public const val BANGUMI: String = "bangumi"
    public const val IMDB: String = "imdb"
    public const val ANIDB: String = "anidb"
    public const val ANILIST: String = "anilist"
    public const val MAL: String = "mal"
    public const val BILIBILI: String = "bilibili"
    public const val DOUBAN: String = "douban"
}

/**
 * 开放结构化播放元数据袋（由来源插件或外部扩展携带，核心不硬编码特定垂类或媒体库字段）。
 */
public data class PlaybackMetadataBag(
    val externalIds: Map<String, String> = emptyMap(),
    val seriesTitle: String? = null,
    val episodeNumber: Int? = null,
    val episodeOffset: Int? = null,
    val sourceProviderId: String? = null,
) {
    public val hasStructuredIdentifiers: Boolean
        get() = externalIds.any { (k, v) -> k.isNotBlank() && v.isNotBlank() }

    public fun externalId(namespace: String): String? =
        externalIds[namespace]?.trim()?.takeIf { it.isNotEmpty() }

    public fun externalLongId(namespace: String): Long? =
        externalId(namespace)?.toLongOrNull()?.takeIf { it > 0L }

    override fun toString(): String =
        "PlaybackMetadataBag(externalIdKeys=${externalIds.keys.sorted()}, " +
            "hasSeriesTitle=${!seriesTitle.isNullOrBlank()}, episodeNumber=$episodeNumber, " +
            "episodeOffset=$episodeOffset, sourceProviderId=$sourceProviderId)"
}

/** 旁挂文件读取结果（含真实文件名与命中后缀，供多格式扩展按后缀分派解析器）。 */
public data class SidecarFile(
    val fileName: String,
    val matchedSuffix: String,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SidecarFile) return false
        return fileName == other.fileName && matchedSuffix == other.matchedSuffix && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = fileName.hashCode()
        result = 31 * result + matchedSuffix.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

public data class MediaWindowReadResult(
    val bytesRead: Long,
    val totalSizeBytes: Long? = null,
)

public data class MediaFingerprintResult(
    val value: String,
    val totalSizeBytes: Long? = null,
)

/** 有界流式媒体切片读取（offset < 0 表示距文件尾倒数；单块 <= 64 KiB，零大数组堆分配）。 */
public fun interface MediaWindowStreamer {
    public suspend fun stream(
        offset: Long,
        maxBytes: Long,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): MediaWindowReadResult?
}

/** 跨 PlayerExtension 会话内只读线索总线（仅补充未设置键，永不触发跨扩展写操作）。 */
public interface SessionSignalBus {
    public val hints: StateFlow<Map<String, String>>
    public fun publish(publisherId: String, entries: Map<String, String>)
}

public class DefaultSessionSignalBus : SessionSignalBus {
    private val lock = Any()
    private val mutableHints = MutableStateFlow<Map<String, String>>(emptyMap())
    override val hints: StateFlow<Map<String, String>> = mutableHints.asStateFlow()

    override fun publish(publisherId: String, entries: Map<String, String>) {
        if (entries.isEmpty()) return
        synchronized(lock) {
            val current = mutableHints.value
            var changed = false
            val next = LinkedHashMap<String, String>(current)
            for ((rawKey, rawValue) in entries) {
                val key = rawKey.trim()
                val value = rawValue.trim()
                if (key.isEmpty() || value.isEmpty()) continue
                if (next[key].isNullOrBlank()) {
                    next[key] = value
                    changed = true
                }
            }
            if (changed) {
                mutableHints.value = next.toMap()
            }
        }
    }
}

/** 播放器向扩展插件公开的不可变媒体技术摘要（零 Media3/MPV 内部类型泄漏）。 */
public data class ExtensionMediaInfo(
    val title: String? = null,
    val containerFormat: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val fps: Double = 0.0,
    val durationMs: Long = 0L,
    val isHdr: Boolean = false,
    val isDolbyVision: Boolean = false,
)

/** 扩展插件读取到的文本字幕载荷（用于翻译/查词/AI 摘要等通用字幕生态插件）。 */
public data class ExtensionSubtitleText(
    val displayName: String,
    val format: String,
    val content: String,
)

/**
 * 协议中立的外部附带媒体资源描述（由外部调用方或宿主按需提供，不向核心引入垂类字段）。
 * [remoteUrl] 仅限经白名单校验的 `http(s)` 地址且严禁携带主视频凭据头；
 * 本地/`content://` 附件由宿主有界暂存后通过 [openBytes] 受控提供，绝不向扩展暴露裸路径。
 */
public data class ExternalMediaAttachment(
    val role: String,
    val displayName: String,
    val formatHint: String = "",
    val remoteUrl: String? = null,
    val openBytes: (suspend (maxBytes: Long) -> ByteArray?)? = null,
) {
    override fun toString(): String =
        "ExternalMediaAttachment(role=$role, displayName=$displayName, formatHint=$formatHint, " +
            "hasRemoteUrl=${!remoteUrl.isNullOrBlank()}, hasOpenBytes=${openBytes != null})"
}

/**
 * 传递给插件的标准化媒体上下文，仅包含定位与流式哈希回调，不含海报墙或账号密码。
 */
public data class MediaPlaybackContext(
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
    val persistHistory: Boolean = true,
    val streamMediaWindow: MediaWindowStreamer = MediaWindowStreamer { _, _, _ -> null },
    val loadSiblingSidecar: suspend (suffixes: List<String>, maxBytes: Long) -> SidecarFile? = { _, _ -> null },
    val externalAttachments: List<ExternalMediaAttachment> = emptyList(),
) {
    override fun toString(): String =
        "MediaPlaybackContext(mediaKey=$mediaKey, fileName=$fileName, urlOrPath=<redacted>, " +
            "stableRemoteKey=$stableRemoteKey, sourceKind=$sourceKind, sourceProviderId=$sourceProviderId, " +
            "fileSizeBytes=$fileSizeBytes, contentUri=${if (contentUri == null) "null" else "<redacted>"}, " +
            "httpHeaders=<redacted>, metadataBag=$metadataBag, logicalPath=<redacted>, siblingCount=${siblingFileNames.size}, " +
            "persistHistory=$persistHistory, externalAttachmentCount=${externalAttachments.size})"
}

/**
 * 低频播放状态快照（与高频 positionMs: StateFlow<Long> 严格分离，避免重组风暴）。
 */
public data class PlaybackStatusSnapshot(
    val isPlaying: Boolean = false,
    val isPaused: Boolean = true,
    val isBuffering: Boolean = false,
    val durationMs: Long = 0L,
    val speed: Float = 1.0f,
)

public data class ExtensionHostServices(
    val appContext: Context,
    val storage: Storage,
    val secretStorage: SecretStorage,
    val appFilesDir: File,
    val httpClientProvider: ExtensionHttpClientProvider,
    val isTvDevice: Boolean = false,
    val hasDocumentPicker: () -> Boolean = { false },
    val publishImage: suspend (
        displayName: String,
        mimeType: String,
        openInput: () -> InputStream,
    ) -> String = { _, _, _ -> throw UnsupportedOperationException("Host does not support image publishing") },
    val sharedProxyUrlFlow: StateFlow<String> = DEFAULT_EMPTY_STRING_FLOW,
) {
    /**
     * 为指定扩展生成严格命名空间隔离的服务视图：
     * `storage` 与 `secretStorage` 强制加上 `ext.<extensionId>:` 前缀，
     * `appFilesDir` 独立作用域至 `files/ext/<extensionId>/`，
     * 防止跨插件与宿主 key/文件碰撞及意外串读（进程内扩展仍属受信任代码）。
     */
    public fun scopedForExtension(extensionId: String): ExtensionHostServices {
        val cleanId = validateExtensionId(extensionId)
        val prefix = "ext.$cleanId:"
        val isolatedStorage = if (storage is NamespacedStorage && storage.namespacePrefix == prefix) {
            storage
        } else {
            NamespacedStorage(storage, prefix)
        }
        val isolatedSecretStorage = if (secretStorage is NamespacedSecretStorage && secretStorage.namespacePrefix == prefix) {
            secretStorage
        } else {
            NamespacedSecretStorage(secretStorage, prefix)
        }
        val isolatedFilesDir = File(File(appFilesDir, "ext"), cleanId).apply { mkdirs() }
        return copy(
            storage = isolatedStorage,
            secretStorage = isolatedSecretStorage,
            appFilesDir = isolatedFilesDir,
        )
    }
}

/** 开放的扩展控制栏图标描述：内置常用语义图标 + 任意自定义矢量图标。 */
public sealed interface ExtensionActionIcon {
    public data object Subtitles : ExtensionActionIcon
    public data object Danmaku : ExtensionActionIcon
    public data object Tune : ExtensionActionIcon
    public data object Comment : ExtensionActionIcon
    public data object Extension : ExtensionActionIcon
    public data class CustomVector(val imageVector: ImageVector) : ExtensionActionIcon
}

/** 扩展控制栏动作建议投放位置。 */
public enum class ExtensionActionPlacement {
    /** 优先展示在主控制栏（空间不足时按 [ExtensionControlAction.priority] 自动溢出进「更多」）。 */
    PRIMARY,
    /** 直接收纳进「更多」面板（不挤占有限的手机顶栏或 TV 底部胶囊宽度）。 */
    OVERFLOW,
}

/**
 * 声明式控制栏扩展操作描述符，由宿主在 TV/手机控制栏按 [priority] 与 [placement] 统一布局并自动溢出至“更多”菜单。
 */
public data class ExtensionControlAction(
    val actionId: String,
    val label: String,
    val icon: ExtensionActionIcon,
    val active: Boolean = false,
    val highlighted: Boolean = false,
    val enabled: Boolean = true,
    val opensSideDrawer: Boolean = false,
    val shortLabel: String = label,
    val priority: Int = 0,
    val placement: ExtensionActionPlacement = ExtensionActionPlacement.PRIMARY,
    val onClick: () -> Unit,
)

private val DEFAULT_EMPTY_STRING_FLOW: StateFlow<String> = MutableStateFlow("").asStateFlow()
private val DEFAULT_FALSE_STATE_FLOW: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
private val DEFAULT_EMPTY_CONTROL_ACTIONS_FLOW: StateFlow<List<ExtensionControlAction>> =
    MutableStateFlow<List<ExtensionControlAction>>(emptyList()).asStateFlow()
private val DEFAULT_EMPTY_STRING_LIST_FLOW: StateFlow<List<String>> =
    MutableStateFlow<List<String>>(emptyList()).asStateFlow()
private val DEFAULT_EMPTY_FLOAT_ARRAY_FLOW: StateFlow<FloatArray> =
    MutableStateFlow(FloatArray(0)).asStateFlow()
private val DEFAULT_FULL_BRIGHTNESS_FLOW: StateFlow<Float> =
    MutableStateFlow(1.0f).asStateFlow()
private val DEFAULT_NULL_MEDIA_INFO_FLOW: StateFlow<ExtensionMediaInfo?> =
    MutableStateFlow<ExtensionMediaInfo?>(null).asStateFlow()
private val EMPTY_SESSION_SIGNAL_BUS: SessionSignalBus = object : SessionSignalBus {
    override val hints: StateFlow<Map<String, String>> = MutableStateFlow<Map<String, String>>(emptyMap()).asStateFlow()
    override fun publish(publisherId: String, entries: Map<String, String>) {}
}

public interface ExtensionPlayerSession {
    public val context: Context
    public val media: MediaPlaybackContext
    /** 跨扩展会话内只读线索总线（热切播放引擎时保留，切集时重建）。 */
    public val signalBus: SessionSignalBus
        get() = EMPTY_SESSION_SIGNAL_BUS
    /** 会话级摘要单飞记忆化（仅缓存几十字节 hex + 总大小；返回 null 或失败时自动驱逐以便重试）。 */
    public suspend fun getOrComputeFingerprint(
        cacheKey: String,
        compute: suspend (MediaWindowStreamer) -> MediaFingerprintResult?,
    ): MediaFingerprintResult? = compute(media.streamMediaWindow)
    /** 高频播放进度流（毫秒），禁止并入 PlaybackStatusSnapshot。 */
    public val positionMs: StateFlow<Long>
    /** 低频状态快照流。 */
    public val playbackState: StateFlow<PlaybackStatusSnapshot>
    /** 播放器媒体元信息流（宽/高/HDR/编码/帧率等）。 */
    public val mediaInfo: StateFlow<ExtensionMediaInfo?>
        get() = DEFAULT_NULL_MEDIA_INFO_FLOW
    /** Seek 跳转完成事件流（新位置毫秒）。 */
    public val seekEvents: Flow<Long>
    /** 同目录兄弟文件名异步更新流（每集独立创建，严禁跨集复用）。 */
    public val siblingFileNamesFlow: StateFlow<List<String>>
        get() = DEFAULT_EMPTY_STRING_LIST_FLOW
    /** 叠加层亮度缩放系数流（用于 HDR 压暗实时合成，1.0f 表示不压暗）。 */
    public val overlayBrightness: StateFlow<Float>
        get() = DEFAULT_FULL_BRIGHTNESS_FLOW
    public val isTvDevice: Boolean
    public fun seekTo(targetPositionMs: Long)
    public fun showToast(message: String)
    /** 委托宿主拉起系统本地文件选择器（已含 ActivityNotFoundException 兜底）。 */
    public fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit)
    /** 读取当前激活或同目录首个文本外挂字幕内容（有界字节上限，供字幕扩展/翻译插件使用）。 */
    public suspend fun readActiveOrSiblingTextSubtitle(maxBytes: Long = 2L * 1024L * 1024L): ExtensionSubtitleText? = null
    /** 将插件生成的文本字幕（SRT/VTT/ASS）挂载为当前播放器的主字幕或副字幕轨。 */
    public suspend fun attachGeneratedSubtitle(
        displayName: String,
        format: String,
        content: String,
        asSecondary: Boolean = false,
    ): Boolean = false
}

public interface ExtensionSessionController {
    /** 视频表面之上的叠加层（如弹幕层）；禁止改变下层 SurfaceView 合成策略。 */
    @Composable
    public fun VideoOverlayContent(modifier: Modifier)

    /** 竖屏详情/评论区扩展槽。 */
    public val hasPortraitCompanion: StateFlow<Boolean>

    /** 竖屏伴生面板当前是否处于折叠态（默认 false 即展开）。 */
    public val isPortraitCompanionCollapsed: StateFlow<Boolean>
        get() = DEFAULT_FALSE_STATE_FLOW

    /** 供宿主在同场播放切集或单次切核重播时保留用户当前的竖屏折叠状态。 */
    public fun restorePortraitCompanionCollapsed(collapsed: Boolean) {}

    @Composable
    public fun PortraitCompanionContent(modifier: Modifier)

    /** 横屏/TV 右侧抽屉扩展槽（大字评论区等）。 */
    public val hasSideDrawer: StateFlow<Boolean>

    @Composable
    public fun SideDrawerContent(
        isTv: Boolean,
        onClose: () -> Unit,
        modifier: Modifier,
    )

    /** 声明式控制栏扩展动作（宿主据此按 priority/placement 统一布局并在超额时自动折叠到“更多”菜单）。 */
    public val controlActions: StateFlow<List<ExtensionControlAction>>
        get() = DEFAULT_EMPTY_CONTROL_ACTIONS_FLOW

    /** 协议中立时间轴密度归一化桶（0f..1f，空数组表示不绘制；纯数据流零插件焦点/触控冲突）。 */
    public val timelineDensityBuckets: StateFlow<FloatArray>
        get() = DEFAULT_EMPTY_FLOAT_ARRAY_FLOW

    /** 插件会话内部是否存在打开的弹窗/覆盖层（宿主据此抑制自动隐藏、TV 抢焦与预测返回）。 */
    public val hasActiveModal: StateFlow<Boolean>
        get() = DEFAULT_FALSE_STATE_FLOW

    /** 返回键/关闭顶层覆盖层请求；若插件关闭了自身弹窗则消费并返回 true。 */
    public fun requestCloseModal(): Boolean = false

    /** 会话级弹窗/面板槽（手动搜番弹窗、弹幕快捷调整抽屉等）。 */
    @Composable
    public fun OverlayDialogsContent()

    public fun onKeyEvent(keyCode: Int): Boolean = false
    public fun release()
}

/** 扩展插件向宿主「存储、诊断与关于」注册的缓存桶描述符。 */
public data class ExtensionCacheBucket(
    val id: String,
    val title: String,
    val subtitle: String,
    val includeInClearAll: Boolean = true,
    val requiresConfirm: Boolean = false,
    val computeSizeBytes: suspend () -> Long,
    val clear: suspend () -> Unit,
)

/** 扩展插件统一备份导出载荷（供宿主口令加密备份归档调用）。 */
public data class ExtensionBackupData(
    val schemaVersion: Int = SPI_VERSION,
    val settings: Map<String, String> = emptyMap(),
    val secrets: Map<String, String> = emptyMap(),
    val opaquePayloadJson: String? = null,
) {
    override fun toString(): String =
        "ExtensionBackupData(schemaVersion=$schemaVersion, settingsCount=${settings.size}, " +
            "secretsCount=${secrets.size}, hasOpaquePayload=${!opaquePayloadJson.isNullOrBlank()})"
}

/**
 * 扩展插件在当前设备与已加载配置下预期的竖屏伴生槽初始形态（供播放页首帧及切集过渡期做零跳动占位）。
 */
public enum class ExtensionPortraitCompanionHint {
    NONE,
    EXPANDED,
    COLLAPSED,
}

public interface PlayerExtension {
    public val id: String
    public val displayName: String
    /** 确定性排序优先级（数值越小越靠前，用于控制栏/设置页稳定排序与 TV 首焦定位）。 */
    public val priority: Int get() = 100
    /** 供 TV 左侧设置栏等窄槽位展示的短名称（默认回退 [displayName]）。 */
    public val shortDisplayName: String get() = displayName

    /** 动态解析本地化扩展展示名（避免应用内切语言后冻结旧语种）。 */
    public fun resolveDisplayName(context: Context): String = displayName

    /** 动态解析本地化扩展短名（供 TV 侧栏与折叠伴生 Tab 使用）。 */
    public fun resolveShortDisplayName(context: Context): String = shortDisplayName

    /**
     * 同步返回该扩展在当前设备与已加载设置下预期的竖屏伴生槽初始形态（纯内存零 I/O）。
     * 默认返回 [ExtensionPortraitCompanionHint.NONE]；具备竖屏伴生区的扩展可覆写以消除进页首帧与切集跳动。
     */
    public fun initialPortraitCompanionHint(isTvDevice: Boolean): ExtensionPortraitCompanionHint =
        ExtensionPortraitCompanionHint.NONE

    public suspend fun initialize(services: ExtensionHostServices) {}
    public fun onTrimMemory(level: Int) {}
    public fun onMediaHistoryRemoved(mediaKey: String) {}
    public fun onMediaHistoryCleared() {}
    /** 单集自然播放完成时通知（供追番进度/观影记录同步插件使用）。 */
    public fun onPlaybackCompleted(mediaKey: String, durationMs: Long) {}
    /** 播放会话结束或切集离开当前媒体时通知（上报最新播放进度）。 */
    public fun onSessionEnded(mediaKey: String, positionMs: Long, durationMs: Long) {}
    /** 动态解析带本地化文案的缓存桶描述符（使用调用方当前语言环境的 [context]）。 */
    public fun storageCacheBuckets(context: Context): List<ExtensionCacheBucket> = emptyList()
    /** 导出插件配置与手动绑定数据；当 [includeSecrets] 为 false 时不得写入任何密钥/令牌。 */
    public suspend fun exportBackupData(includeSecrets: Boolean): ExtensionBackupData? = null
    /** 恢复插件配置与手动绑定数据。 */
    public suspend fun importBackupData(data: ExtensionBackupData, includeSecrets: Boolean) {}

    public fun createSession(session: ExtensionPlayerSession): ExtensionSessionController

    @Composable
    public fun SettingsSectionContent(
        isTv: Boolean,
        showMessage: (String) -> Unit,
    )
}

/**
 * 纯净播放器宿主对外暴露的扩展注册中心（SPI v1）。
 * `:player-core-spi` 零实现依赖；宿主向每个插件自动注入 `ext.<pluginId>:` 命名空间隔离存储与专属 `files/ext/<pluginId>/` 目录。
 */
public object PlayerExtensionHost {
    private val extensionsList = CopyOnWriteArrayList<PlayerExtension>()
    private val _extensions = MutableStateFlow<List<PlayerExtension>>(emptyList())
    public val extensions: StateFlow<List<PlayerExtension>> = _extensions.asStateFlow()

    private val initMutex = Mutex()
    private val initializedIds = ConcurrentHashMap.newKeySet<String>()
    private val _initialized = MutableStateFlow(false)
    public val initialized: StateFlow<Boolean> = _initialized.asStateFlow()

    @Volatile
    private var initializedServices: ExtensionHostServices? = null

    @Volatile
    private var defaultServicesProvider: ((Context) -> ExtensionHostServices)? = null

    private const val MAX_CONSECUTIVE_DISCOVERY_FAILURES = 8

    /** 由宿主核心在启动时注入默认 [ExtensionHostServices] 工厂，消除 SPI 对核心模块的反向依赖。 */
    public fun configureDefaultServicesProvider(provider: (Context) -> ExtensionHostServices) {
        defaultServicesProvider = provider
    }

    public fun registerIfAbsent(extension: PlayerExtension): Boolean {
        val cleanId = validateExtensionId(extension.id)
        synchronized(this) {
            if (extensionsList.any { it.id == cleanId }) return false
            val sorted = (extensionsList + extension).sortedWith(
                compareBy<PlayerExtension>({ it.priority }, { it.id }),
            )
            extensionsList.clear()
            extensionsList.addAll(sorted)
            _extensions.value = extensionsList.toList()
            return true
        }
    }

    public fun register(extension: PlayerExtension) {
        registerIfAbsent(extension)
    }

    /**
     * 通过标准 [ServiceLoader] 从 `META-INF/services/...PlayerExtension` 发现并注册插件，
     * 使 `:androidApp` 宿主与 `:ext-*` 及第三方插件保持零编译期耦合。
     */
    public fun discoverAndRegister(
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

    public fun discoverFromIterator(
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
            val registered = try {
                registerIfAbsent(ext)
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
            if (registered) {
                discovered += ext
            }
        }
        return discovered
    }

    public fun unregister(id: String) {
        synchronized(this) {
            extensionsList.removeAll { it.id == id }
            initializedIds.remove(id)
            _extensions.value = extensionsList.toList()
        }
    }

    public suspend fun initializeAll(services: ExtensionHostServices) {
        initMutex.withLock {
            initializeLocked(services)
        }
    }

    /** 确保所有已注册扩展至少完成一次幂等初始化；若已有新动态注册扩展则仅补初始化新增项。 */
    public suspend fun ensureInitialized(servicesProvider: () -> ExtensionHostServices) {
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
            runSuspendCatching {
                val scoped = services.scopedForExtension(ext.id)
                ext.initialize(scoped)
            }.onSuccess {
                initializedIds.add(ext.id)
            }.onFailure { err ->
                runCatching { android.util.Log.w("UvUExtHost", "Extension initialize failed (${ext.id}): ${err.javaClass.simpleName}") }
            }
        }
        _initialized.value = true
    }

    public fun resetInitializationForTest() {
        initializedIds.clear()
        initializedServices = null
        _initialized.value = false
    }

    /** 返回全部已注册插件声明的存储缓存桶（先幂等确保插件完成初始化，使用调用方当前语言环境 [context] 解析本地化文案）。 */
    public suspend fun allStorageCacheBuckets(context: Context): List<ExtensionCacheBucket> {
        val appContext = context.applicationContext
        val provider = defaultServicesProvider
        if (provider != null) {
            ensureInitialized { provider(appContext) }
        }
        return extensionsList.flatMap { ext ->
            runCatching { ext.storageCacheBuckets(context) }.getOrDefault(emptyList())
        }
    }

    public fun notifyTrimMemory(level: Int) {
        for (ext in extensionsList) {
            runCatching { ext.onTrimMemory(level) }
        }
    }

    public fun notifyMediaHistoryRemoved(mediaKey: String) {
        for (ext in extensionsList) {
            runCatching { ext.onMediaHistoryRemoved(mediaKey) }
        }
    }

    public fun notifyMediaHistoryCleared() {
        for (ext in extensionsList) {
            runCatching { ext.onMediaHistoryCleared() }
        }
    }

    public fun notifyPlaybackCompleted(mediaKey: String, durationMs: Long) {
        for (ext in extensionsList) {
            runCatching { ext.onPlaybackCompleted(mediaKey, durationMs) }
        }
    }

    public fun notifySessionEnded(mediaKey: String, positionMs: Long, durationMs: Long) {
        for (ext in extensionsList) {
            runCatching { ext.onSessionEnded(mediaKey, positionMs, durationMs) }
        }
    }

    public suspend fun exportAllBackupData(
        context: Context,
        includeSecrets: Boolean,
    ): Map<String, ExtensionBackupData> {
        val appContext = context.applicationContext
        defaultServicesProvider?.let { provider -> ensureInitialized { provider(appContext) } }
        val result = LinkedHashMap<String, ExtensionBackupData>()
        for (ext in extensionsList) {
            val payload = runSuspendCatching { ext.exportBackupData(includeSecrets) }
                .onFailure { err ->
                    runCatching { android.util.Log.w("UvUExtHost", "Extension backup export failed (${ext.id}): ${err.javaClass.simpleName}") }
                }
                .getOrNull()
            if (payload != null) {
                result[ext.id] = payload
            }
        }
        return result
    }

    public suspend fun importAllBackupData(
        context: Context,
        dataByExtId: Map<String, ExtensionBackupData>,
        includeSecrets: Boolean,
    ): Int {
        val appContext = context.applicationContext
        defaultServicesProvider?.let { provider -> ensureInitialized { provider(appContext) } }
        var restoredCount = 0
        for (ext in extensionsList) {
            val payload = dataByExtId[ext.id] ?: continue
            runSuspendCatching { ext.importBackupData(payload, includeSecrets) }
                .onSuccess { restoredCount++ }
                .onFailure { err ->
                    runCatching { android.util.Log.w("UvUExtHost", "Extension backup import failed (${ext.id}): ${err.javaClass.simpleName}") }
                }
        }
        return restoredCount
    }
}
