package io.github.beingnoability.uvuplayer.core.media

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.io.OrderedChapterSibling
import io.github.beingnoability.uvuplayer.core.io.PlaybackByteSessionFactory
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.extension.ExternalMediaAttachment
import io.github.beingnoability.uvuplayer.extension.MediaWindowReadResult
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import io.github.beingnoability.uvuplayer.extension.SidecarFile
import java.io.File

/**
 * 同目录字幕、旁挂文件与选集队列查询的协议中立上下文（`toString()` 严格脱敏）：
 * 携带真实文件名提示、会话隔离 token 与 HTTP 请求上下文，零破坏 `:player-core-spi` v1。
 */
public data class SiblingMediaContext(
    val mediaKey: String? = null,
    val contentUri: String? = null,
    val playUrl: String = "",
    val recordUrl: String = "",
    val videoTitle: String = "",
    val fileNameHint: String = "",
    val headers: Map<String, String> = emptyMap(),
    val allowInsecureTls: Boolean = false,
    val launchSessionToken: String? = null,
    val fileSizeBytes: Long? = null,
) {
    override fun toString(): String =
        "SiblingMediaContext(mediaKey=$mediaKey, fileNameHint=$fileNameHint, hasToken=${!launchSessionToken.isNullOrBlank()})"
}

/** 候选外挂字幕：展示名、下载到临时文件动作，以及可选的零落盘随机读源（用于 200 MiB `.sup` 与 VobSub `.idx+.sub`）。 */
public data class SiblingSubtitleCandidate(
    val displayName: String,
    val byteSourceFactory: (() -> MediaByteSource)? = null,
    val companionByteSourceFactory: (() -> MediaByteSource)? = null,
    val fetch: suspend (dest: File) -> Boolean,
)

/** 媒体源播放准备请求（可来自 Intent 参数或最近播放记录）。 */
public data class PlaybackPrepareRequest(
    val url: String,
    val providerId: String,
    val contentUri: String? = null,
    val mediaKey: String? = null,
    val fileSizeBytes: Long? = null,
    val title: String = "",
    val metadataBag: PlaybackMetadataBag? = null,
    val launchSessionToken: String? = null,
)

/**
 * 准备完成的播放目标（完全数据源无关，零 SMB/具体协议结构体泄漏）：
 * 自定义流协议来源（如 SMB2/3 或第三方网盘插件）通过 [byteSessionFactory] 接入统一随机读管线。
 */
public data class PreparedPlaybackTarget(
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
    val logicalPath: String = "",
    val byteSessionFactory: PlaybackByteSessionFactory? = null,
    val allowInsecureTls: Boolean = false,
    val externalAttachments: List<ExternalMediaAttachment> = emptyList(),
    val persistHistoryOverride: Boolean? = null,
) {
    override fun toString(): String =
        "PreparedPlaybackTarget(url=<redacted>, headers=<redacted>, providerId=$providerId, mediaKey=$mediaKey)"
}

/** 媒体源管理页展示的一条已添加来源。 */
public data class MediaSourceEntryItem(
    val providerId: String,
    val id: String,
    val name: String,
    val subtitle: String,
    val credentialUnavailable: Boolean = false,
    val isDirectory: Boolean = false,
    val securityBadge: String? = null,
)

/** “添加媒体源”弹窗中的候选项。 */
public data class AddSourceChoice(
    val choiceId: String,
    val label: String,
)

/**
 * 统一媒体源提供者 SPI v1 契约：
 * 可内置或通过 `ServiceLoader<MediaSourceProvider>` 动态注册，
 * 供媒体源列表、最近播放、播放器核心、前缀哈希、随机读会话、有序章节与外挂字幕统一调用。
 */
public interface MediaSourceProvider {
    public val providerId: String
    public val displayName: String
    public val supportedProviderIds: Set<String> get() = setOf(providerId)
    public val addChoices: List<AddSourceChoice> get() = emptyList()
    public val settingsCategoryTitle: String? get() = null
    public val settingsCategorySubtitle: String? get() = null
    public val settingsIcon: ImageVector get() = Icons.Rounded.Storage
    public val defaultSourceKind: MediaSourceKind get() = MediaSourceKind.EXTERNAL

    /** 动态解析本地化展示名（避免启动期缓存导致应用内切语言后残留旧语种）。 */
    public fun resolveDisplayName(context: Context): String = displayName

    /** 动态解析本地化「添加媒体源」选项列表。 */
    public fun resolveAddChoices(context: Context): List<AddSourceChoice> = addChoices

    /** 动态解析设置页分类标题。 */
    public fun resolveSettingsCategoryTitle(context: Context): String? = settingsCategoryTitle

    /** 动态解析设置页分类副标题。 */
    public fun resolveSettingsCategorySubtitle(context: Context): String? = settingsCategorySubtitle

    public fun handlesProvider(providerId: String): Boolean = providerId in supportedProviderIds

    /** 根据历史记录中的 mediaKey / contentUri 推断该提供者是否归属此定位符。 */
    public fun matchesLocator(mediaKey: String?, contentUri: String?): Boolean = false

    /** 从准备好的播放目标生成用于最近播放与断点续播的稳定 recordKey。 */
    public fun resolveRecordKey(target: PreparedPlaybackTarget): String =
        target.mediaKey ?: MediaKeys.external(target.contentUri ?: target.recordUrl.ifBlank { target.url })

    /** 解析供插件缓存复用的稳定远程键（默认仅 HTTP(S) 规范地址视为稳定远程键）。 */
    public fun stableRemoteKey(target: PreparedPlaybackTarget, recordKey: String = resolveRecordKey(target)): String? {
        val identity = target.recordUrl.ifBlank { target.url }
        return identity.takeIf { it.startsWith("http", ignoreCase = true) }
    }

    /** 将准备完成的播放目标映射为扩展插件所需的 [ExtensionSourceKind]。 */
    public fun resolveExtensionSourceKind(target: PreparedPlaybackTarget): ExtensionSourceKind =
        ExtensionSourceKind.CUSTOM

    /** 解析供插件识别目录层级（季/篇章/库类别）使用的脱敏解码逻辑路径（严禁包含主机 IP、凭据或查询签名）。 */
    public fun resolveLogicalPath(target: PreparedPlaybackTarget): String = target.logicalPath

    /** 将本来源相关的原始播放错误映射为（标题, 提示）二元组；非本来源错误返回 null 走通用错误映射。 */
    public fun formatPlaybackError(rawError: String): Pair<String, String?>? = null

    /** 带本地化 Context 的来源错误映射入口（默认回退无 Context 版本）。 */
    public fun formatPlaybackError(context: Context, rawError: String): Pair<String, String?>? =
        formatPlaybackError(rawError)

    public fun isValidLaunchLocator(request: PlaybackPrepareRequest): Boolean =
        request.url.isNotBlank()

    /**
     * 为播前容器探测等短时任务打开数据源无关的随机读源。
     * 返回 null 时由宿主按 HTTP(S) / SAF `content://` / 本地路径默认打开。
     */
    public suspend fun openByteSource(
        context: Context,
        target: PreparedPlaybackTarget,
    ): MediaByteSource? {
        val factory = target.byteSessionFactory ?: return null
        val session = factory.openSession()
        val inner = try {
            session.openMainByteSource()
        } catch (t: Throwable) {
            runCatching { session.close() }
            throw t
        }
        return object : MediaByteSource by inner {
            override fun abort() {
                runCatching { inner.abort() }
                runCatching { session.abortSession() }
            }

            override fun close() {
                runCatching { inner.close() }
                runCatching { session.close() }
            }
        }
    }

    /**
     * 枚举有序章节 / 片段链接 MKV 的同目录兄弟片段（数据源无关，替代旧 SMB 硬编码扫描）。
     */
    public suspend fun listOrderedChapterSiblings(
        context: Context,
        target: PreparedPlaybackTarget,
    ): List<OrderedChapterSibling> = emptyList()

    /**
     * 从「继续观看」点击启动前的零网络预校验：
     * 仅做本地连接/定位符/凭据校验并还原规范 [PreparedPlaybackTarget.recordUrl]，
     * 严禁发起 302 重定向探测，避免进入播放器后二次探测导致一次性签名 URL 401。
     */
    public suspend fun validateRecentLaunch(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget {
        val canonicalUrl = request.url.ifBlank { request.contentUri.orEmpty() }
        check(canonicalUrl.isNotBlank()) { "Invalid playback URL" }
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

    public suspend fun preparePlayback(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget

    /**
     * 有界流式媒体切片读取（offset >= 0 为文件头偏移，offset < 0 为距文件尾倒数；单块 <= 64 KiB，零大数组分配）。
     */
    public suspend fun streamMediaWindow(
        context: Context?,
        media: PlayableMedia,
        offset: Long,
        maxBytes: Long,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): MediaWindowReadResult? = null

    /**
     * 按有序后缀列表直连探测并读取同目录同主干名的旁挂文件（如 `$stem.$suffix`），避免远端额外列目录开销。
     * 不存在或超过 [maxBytes] 时返回 null。
     */
    public suspend fun loadSiblingSidecar(
        context: Context?,
        media: PlayableMedia,
        suffixes: List<String>,
        maxBytes: Long,
    ): SidecarFile? = null

    /** 带完整同目录上下文（`fileNameHint`/`launchSessionToken`/`allowInsecureTls`）的旁挂文件探测重载。 */
    public suspend fun loadSiblingSidecar(
        context: Context?,
        media: SiblingMediaContext,
        suffixes: List<String>,
        maxBytes: Long,
    ): SidecarFile? = loadSiblingSidecar(
        context = context,
        media = PlayableMedia(
            url = media.playUrl.ifBlank { media.recordUrl },
            headers = media.headers,
            title = media.fileNameHint.ifBlank { media.videoTitle },
            sourceKind = defaultSourceKind,
            providerId = providerId,
            contentUri = media.contentUri,
            mediaKey = media.mediaKey,
        ),
        suffixes = suffixes,
        maxBytes = maxBytes,
    )

    public suspend fun listSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
        videoTitle: String,
        preference: String = "sc",
    ): List<SiblingSubtitleCandidate> = emptyList()

    /** 带完整同目录上下文的自动同目录字幕候选枚举重载。 */
    public suspend fun listSiblingSubtitles(
        context: Context?,
        media: SiblingMediaContext,
        preference: String = "sc",
    ): List<SiblingSubtitleCandidate> = listSiblingSubtitles(
        context = context,
        mediaKey = media.mediaKey,
        contentUri = media.contentUri,
        videoTitle = media.fileNameHint.ifBlank { media.videoTitle },
        preference = preference,
    )

    public suspend fun listAllSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
    ): List<SiblingSubtitleCandidate> = emptyList()

    /** 带完整同目录上下文的全量同目录字幕枚举重载（供「从同目录选择字幕」使用）。 */
    public suspend fun listAllSiblingSubtitles(
        context: Context?,
        media: SiblingMediaContext,
    ): List<SiblingSubtitleCandidate> = listAllSiblingSubtitles(
        context = context,
        mediaKey = media.mediaKey,
        contentUri = media.contentUri,
    )

    /**
     * 为从「继续观看」或外部直达起播的单集异步补建同目录剧集队列（按当前浏览排序预设排序）。
     * 无法枚举同目录（如单文件 SAF `content://`）或目录内不足 2 个视频时返回 null。
     */
    public suspend fun buildSiblingQueue(
        context: Context,
        media: PlayableMedia,
    ): PlaybackQueue? = null

    /** 带完整同目录上下文的异步同目录剧集队列补建重载。 */
    public suspend fun buildSiblingQueue(
        context: Context,
        media: SiblingMediaContext,
        fallbackMedia: PlayableMedia,
    ): PlaybackQueue? = buildSiblingQueue(context, fallbackMedia)

    public suspend fun loadItems(context: Context): List<MediaSourceEntryItem> = emptyList()

    public fun supportsEdit(itemId: String): Boolean = false

    public suspend fun removeItem(context: Context, itemId: String) {}

    @Composable
    public fun AddChoiceFlow(
        choiceId: String,
        onItemsUpdated: () -> Unit,
        onDismiss: () -> Unit,
        onError: (String) -> Unit,
    ) {}

    @Composable
    public fun EditItemFlow(
        itemId: String,
        onItemsUpdated: () -> Unit,
        onDismiss: () -> Unit,
        onError: (String) -> Unit,
    ) {}

    @Composable
    public fun BrowserContent(
        itemId: String,
        initialPath: String?,
        onPlay: (PlayableMedia) -> Unit,
        onExit: () -> Unit,
    ) {}

    @Composable
    public fun SettingsSectionContent(
        isTv: Boolean,
        showMessage: (String) -> Unit,
    ) {}
}
