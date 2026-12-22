package io.github.beingnoability.uvuplayer.core.media

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import java.io.File

/** 候选外挂字幕：展示名、下载到临时文件动作，以及可选的零落盘随机读源（用于 200 MiB `.sup` 与 VobSub `.idx+.sub`）。 */
data class SiblingSubtitleCandidate(
    val displayName: String,
    val byteSourceFactory: (() -> MediaByteSource)? = null,
    val companionByteSourceFactory: (() -> MediaByteSource)? = null,
    val fetch: suspend (dest: File) -> Boolean,
)

/** 媒体文件前缀 MD5 与总大小结果（用于弹幕/插件匹配）。 */
data class MediaPrefixHash(
    val sizeBytes: Long,
    val prefixMd5Hex: String,
)

/** 媒体源播放准备请求（可来自 Intent 参数或最近播放记录）。 */
data class PlaybackPrepareRequest(
    val url: String,
    val providerId: String,
    val contentUri: String? = null,
    val mediaKey: String? = null,
    val fileSizeBytes: Long? = null,
    val title: String = "",
    val metadataBag: PlaybackMetadataBag? = null,
)

/** 准备完成的播放目标（包含脱敏后的记录 URL、鉴权头、重定向策略及 SMB 直连元数据）。 */
data class PreparedPlaybackTarget(
    val url: String,
    val recordUrl: String = url,
    val headers: Map<String, String> = emptyMap(),
    val httpRedirectPolicy: HttpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
    val contentUri: String? = null,
    val mediaKey: String? = null,
    val providerId: String,
    val sourceKind: MediaSourceKind = MediaSourceKind.EXTERNAL,
    val fileSizeBytes: Long? = null,
    val metadataBag: PlaybackMetadataBag? = null,
    val smbConnection: SmbConnection? = null,
    val smbRelativePath: String? = null,
    val allowInsecureTls: Boolean = false,
) {
    override fun toString(): String =
        "PreparedPlaybackTarget(url=<redacted>, headers=<redacted>, providerId=$providerId, mediaKey=$mediaKey)"
}

/** 媒体源管理页展示的一条已添加来源。 */
data class MediaSourceEntryItem(
    val providerId: String,
    val id: String,
    val name: String,
    val subtitle: String,
    val credentialUnavailable: Boolean = false,
    val isDirectory: Boolean = false,
    val securityBadge: String? = null,
)

/** “添加媒体源”弹窗中的候选项。 */
data class AddSourceChoice(
    val choiceId: String,
    val label: String,
)

/**
 * 统一媒体源提供者 SPI 契约：
 * 由 [MediaSourceRegistry] 索引并提供给媒体源列表、最近播放、播放器 Activity、
 * 前缀哈希计算、同目录外挂字幕与设置页扩展分类，避免核心 UI/播放器直接耦合具体存储实现。
 */
interface MediaSourceProvider {
    val providerId: String
    val displayName: String
    val supportedProviderIds: Set<String> get() = setOf(providerId)
    val addChoices: List<AddSourceChoice> get() = emptyList()
    val settingsCategoryTitle: String? get() = null
    val settingsCategorySubtitle: String? get() = null
    val settingsIcon: ImageVector get() = Icons.Rounded.Storage
    val defaultSourceKind: MediaSourceKind get() = MediaSourceKind.EXTERNAL

    fun handlesProvider(providerId: String): Boolean = providerId in supportedProviderIds

    /** 根据历史记录中的 mediaKey / contentUri 推断该提供者是否归属此定位符。 */
    fun matchesLocator(mediaKey: String?, contentUri: String?): Boolean = false

    /** 从准备好的播放目标生成用于最近播放与断点续播的稳定 recordKey。 */
    fun resolveRecordKey(target: PreparedPlaybackTarget): String =
        target.mediaKey ?: MediaKeys.external(target.contentUri ?: target.recordUrl.ifBlank { target.url })

    /** 解析供插件缓存复用的稳定远程键（默认仅 HTTP(S) 规范地址视为稳定远程键）。 */
    fun stableRemoteKey(target: PreparedPlaybackTarget, recordKey: String = resolveRecordKey(target)): String? {
        val identity = target.recordUrl.ifBlank { target.url }
        return identity.takeIf { it.startsWith("http", ignoreCase = true) }
    }

    /** 将准备完成的播放目标映射为扩展插件所需的 [ExtensionSourceKind]。 */
    fun resolveExtensionSourceKind(target: PreparedPlaybackTarget): ExtensionSourceKind =
        ExtensionSourceKind.EXTERNAL_INTENT

    /** 解析供插件识别目录层级（季/篇章/库类别）使用的脱敏解码逻辑路径（严禁包含主机 IP、凭据或查询签名）。 */
    fun resolveLogicalPath(target: PreparedPlaybackTarget): String = ""

    /** 将本来源相关的原始播放错误映射为（标题, 提示）二元组；非本来源错误返回 null 走通用错误映射。 */
    fun formatPlaybackError(rawError: String): Pair<String, String?>? = null

    fun isValidLaunchLocator(request: PlaybackPrepareRequest): Boolean =
        request.url.isNotBlank()

    /**
     * 从「继续观看」点击启动前的零网络预校验：
     * 仅做本地连接/定位符/凭据校验并还原规范 [PreparedPlaybackTarget.recordUrl]，
     * 严禁发起 302 重定向探测，避免进入播放器后二次探测导致一次性签名 URL 401。
     */
    suspend fun validateRecentLaunch(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget {
        val canonicalUrl = request.url.ifBlank { request.contentUri.orEmpty() }
        check(canonicalUrl.isNotBlank()) { "播放地址无效" }
        return PreparedPlaybackTarget(
            url = canonicalUrl,
            recordUrl = canonicalUrl,
            headers = emptyMap(),
            httpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
            contentUri = request.contentUri,
            mediaKey = request.mediaKey,
            providerId = request.providerId.ifBlank { providerId },
            sourceKind = defaultSourceKind,
            fileSizeBytes = request.fileSizeBytes,
            metadataBag = request.metadataBag,
        )
    }

    suspend fun preparePlayback(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget

    suspend fun computePrefixMd5AndSize(
        context: Context?,
        media: PlayableMedia,
        maxBytes: Long,
    ): MediaPrefixHash? = null

    /**
     * 按有序后缀列表直连探测并读取同目录同主干名的旁挂文件（如 `$stem.$suffix`），避免远端额外列目录开销。
     * 不存在或超过 [maxBytes] 时返回 null。
     */
    suspend fun loadSiblingSidecar(
        context: Context?,
        media: PlayableMedia,
        suffixes: List<String>,
        maxBytes: Long,
    ): ByteArray? = null

    suspend fun listSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
        videoTitle: String,
        preference: String = "sc",
    ): List<SiblingSubtitleCandidate> = emptyList()

    suspend fun listAllSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
    ): List<SiblingSubtitleCandidate> = emptyList()

    /**
     * 为从「继续观看」或外部直达起播的单集异步补建同目录剧集队列（按当前浏览排序预设排序）。
     * 无法枚举同目录（如单文件 SAF `content://`）或目录内不足 2 个视频时返回 null。
     */
    suspend fun buildSiblingQueue(
        context: Context,
        media: PlayableMedia,
    ): PlaybackQueue? = null

    suspend fun loadItems(context: Context): List<MediaSourceEntryItem> = emptyList()

    fun supportsEdit(itemId: String): Boolean = false

    suspend fun removeItem(context: Context, itemId: String) {}

    @Composable
    fun AddChoiceFlow(
        choiceId: String,
        onItemsUpdated: () -> Unit,
        onDismiss: () -> Unit,
        onError: (String) -> Unit,
    ) {}

    @Composable
    fun EditItemFlow(
        itemId: String,
        onItemsUpdated: () -> Unit,
        onDismiss: () -> Unit,
        onError: (String) -> Unit,
    ) {}

    @Composable
    fun BrowserContent(
        itemId: String,
        onPlay: (PlayableMedia) -> Unit,
        onExit: () -> Unit,
    ) {}

    @Composable
    fun SettingsSectionContent(
        isTv: Boolean,
        showMessage: (String) -> Unit,
    ) {}
}
