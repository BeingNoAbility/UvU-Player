package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.extension.ExternalMediaAttachment
import io.github.beingnoability.uvuplayer.extension.SidecarFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 外部调用方随 Intent 传入的外挂字幕条目（仅驻内存会话）。 */
data class ExternalInitialSubtitle(
    val displayName: String,
    val uriOrPath: String,
    val contentUri: String? = null,
    val enabled: Boolean = false,
    val isRemoteHttp: Boolean = false,
    /** 已清洗的字幕格式后缀（严格 `^[a-z0-9]{2,4}$` 白名单），与展示名解耦。 */
    val formatExtension: String? = null,
) {
    override fun toString(): String =
        "ExternalInitialSubtitle(displayName=$displayName, ext=$formatExtension, enabled=$enabled, isRemoteHttp=$isRemoteHttp)"
}

/** 外部调用方随 Intent 传入的外挂音轨条目（仅驻内存会话）。 */
data class ExternalInitialAudio(
    val displayName: String,
    val uriOrPath: String,
    val contentUri: String? = null,
    val language: String? = null,
    val isRemoteHttp: Boolean = false,
) {
    override fun toString(): String =
        "ExternalInitialAudio(displayName=$displayName, isRemoteHttp=$isRemoteHttp)"
}

/** 纯内存临时直链目标（SMB / WebDAV / HTTP Basic），绝不落盘、退出即销毁。 */
sealed interface EphemeralDirectSource {
    data class Smb(
        val connection: SmbConnection,
        val relativePath: String,
        val sanitizedUrl: String,
    ) : EphemeralDirectSource {
        override fun toString(): String = "EphemeralDirectSource.Smb(sanitizedUrl=<redacted>)"
    }

    data class WebDav(
        val playbackUrl: String,
        val sanitizedUrl: String,
        val headers: Map<String, String>,
        val allowInsecureTls: Boolean = false,
    ) : EphemeralDirectSource {
        override fun toString(): String = "EphemeralDirectSource.WebDav(sanitizedUrl=<redacted>)"
    }
}

/** HTTP(S) 目录枚举或精准探测结果的单次会话缓存条目。 */
data class CachedHttpDirectoryListing(
    val supported: Boolean,
    val entries: List<MediaEntry> = emptyList(),
)

/** HTTP(S) 精准探测命中的单条同目录资源（绝不跨会话复用）。 */
data class CachedHttpProbedResource(
    val displayName: String,
    val url: String,
    val contentLength: Long = -1L,
)

/**
 * 严格绑定单个 [ExternalLaunchSession] 的纯内存同目录发现缓存：
 * 让字幕自动挂载、手动「同目录选择」、扩展字幕读取与旁挂弹幕探测共享一次探测，随 token 销毁。
 */
class SiblingDiscoveryCache {
    private val dirListings = ConcurrentHashMap<String, CachedHttpDirectoryListing>()
    private val inFlightDirListings = ConcurrentHashMap<String, CompletableDeferred<CachedHttpDirectoryListing>>()
    private val probedSubtitles = ConcurrentHashMap<String, List<CachedHttpProbedResource>>()
    private val probedSidecars = ConcurrentHashMap<String, SidecarFile?>()
    private val sidecarAttempted = ConcurrentHashMap.newKeySet<String>()

    fun getDirectoryListing(dirKey: String): CachedHttpDirectoryListing? = dirListings[dirKey]
    fun putDirectoryListing(dirKey: String, value: CachedHttpDirectoryListing) {
        dirListings[dirKey] = value
    }

    /** 单飞合并同一目录的并发枚举请求（起播后字幕/弹幕/选集队列 3 路并发仅发 1 次 PROPFIND/HTML 请求）。 */
    suspend fun getOrComputeDirectoryListing(
        dirKey: String,
        compute: suspend () -> CachedHttpDirectoryListing,
    ): CachedHttpDirectoryListing {
        dirListings[dirKey]?.let { return it }
        val mine = CompletableDeferred<CachedHttpDirectoryListing>()
        val existing = inFlightDirListings.putIfAbsent(dirKey, mine)
        if (existing != null) {
            return try {
                existing.await()
            } catch (_: Throwable) {
                // 若是当前跟随协程自身被取消则立即透传；若是前驱协程超时/异常，则由仍存活的跟随协程独立回退
                currentCoroutineContext().ensureActive()
                dirListings[dirKey] ?: compute()
            }
        }
        return try {
            val computed = compute()
            dirListings[dirKey] = computed
            mine.complete(computed)
            computed
        } catch (t: Throwable) {
            mine.completeExceptionally(t)
            throw t
        } finally {
            inFlightDirListings.remove(dirKey, mine)
        }
    }

    fun getProbedSubtitles(stemKey: String): List<CachedHttpProbedResource>? = probedSubtitles[stemKey]
    fun putProbedSubtitles(stemKey: String, value: List<CachedHttpProbedResource>) {
        probedSubtitles[stemKey] = value
    }

    fun hasSidecarResult(sidecarKey: String): Boolean = sidecarAttempted.contains(sidecarKey)
    fun getSidecarResult(sidecarKey: String): SidecarFile? = probedSidecars[sidecarKey]
    fun putSidecarResult(sidecarKey: String, value: SidecarFile?) {
        if (value != null) {
            probedSidecars[sidecarKey] = value
        } else {
            probedSidecars.remove(sidecarKey)
        }
        sidecarAttempted.add(sidecarKey)
    }
}

/**
 * 外部拉起一次性纯内存会话状态：
 * 承载清洗后 HTTP 头、临时直链凭据、外挂字幕/音轨/弹幕与临时暂存目录，
 * 绝不进入 Intent Extras、`SavedState`、SQLite DB、日志或加密备份。
 */
class ExternalLaunchSession(
    val token: String,
    val mainOriginUrl: String,
    val headers: Map<String, String> = emptyMap(),
    val externalSubtitles: List<ExternalInitialSubtitle> = emptyList(),
    val externalAudioTracks: List<ExternalInitialAudio> = emptyList(),
    val externalAttachments: List<ExternalMediaAttachment> = emptyList(),
    val ephemeralDirectSource: EphemeralDirectSource? = null,
    val tempStagingDir: File? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    val siblingDiscoveryCache: SiblingDiscoveryCache = SiblingDiscoveryCache()
    /**
     * 精确判定当前播放条目是否为本会话主集（严禁使用去 query 后的 URL 比较，防止 `stream?id=101` 与 `stream?id=102` 误串挂外挂资源）。
     */
    fun matchesMainItem(playUrl: String, contentUri: String? = null): Boolean {
        if (!contentUri.isNullOrBlank() && contentUri == mainOriginUrl) return true
        return playUrl == mainOriginUrl
    }

    /** 仅当目标 URL 与主视频严格同源 `(scheme, host, port)` 时返回会话 HTTP 头，跨源自动剥离。 */
    fun headersForUrl(targetUrl: String): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        return if (ExternalUriSecurityPolicy.sameOriginSchemeHostPort(mainOriginUrl, targetUrl)) {
            headers
        } else {
            emptyMap()
        }
    }

    internal fun cleanupStagingDir() {
        tempStagingDir?.let { dir -> runCatching { dir.deleteRecursively() } }
    }
}

/**
 * 进程内外部播放会话注册表：
 * 有界 LRU（最多 4 会话，TTL 30 分钟），防止异常场景内存与临时文件泄漏。
 */
object ExternalLaunchSessionRegistry {

    private const val MAX_SESSIONS = 4
    private const val SESSION_TTL_MS = 30L * 60L * 1000L

    private val lock = Any()
    private val sessions = LinkedHashMap<String, ExternalLaunchSession>(MAX_SESSIONS + 1, 0.75f, true)

    fun register(
        mainOriginUrl: String,
        headers: Map<String, String> = emptyMap(),
        externalSubtitles: List<ExternalInitialSubtitle> = emptyList(),
        externalAudioTracks: List<ExternalInitialAudio> = emptyList(),
        externalAttachments: List<ExternalMediaAttachment> = emptyList(),
        ephemeralDirectSource: EphemeralDirectSource? = null,
        tempStagingDir: File? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val token = UUID.randomUUID().toString()
        val session = ExternalLaunchSession(
            token = token,
            mainOriginUrl = mainOriginUrl,
            headers = headers,
            externalSubtitles = externalSubtitles,
            externalAudioTracks = externalAudioTracks,
            externalAttachments = externalAttachments,
            ephemeralDirectSource = ephemeralDirectSource,
            tempStagingDir = tempStagingDir,
            createdAtMs = nowMs,
        )
        val evicted = mutableListOf<ExternalLaunchSession>()
        synchronized(lock) {
            evictExpiredLocked(nowMs, evicted)
            sessions[token] = session
            while (sessions.size > MAX_SESSIONS) {
                val eldestKey = sessions.entries.firstOrNull()?.key ?: break
                sessions.remove(eldestKey)?.let { evicted += it }
            }
        }
        evicted.forEach { it.cleanupStagingDir() }
        return token
    }

    fun get(token: String?, nowMs: Long = System.currentTimeMillis()): ExternalLaunchSession? {
        if (token.isNullOrBlank()) return null
        val evicted = mutableListOf<ExternalLaunchSession>()
        val found = synchronized(lock) {
            evictExpiredLocked(nowMs, evicted)
            sessions[token]
        }
        evicted.forEach { it.cleanupStagingDir() }
        return found
    }

    /**
     * 严格按 `(launchSessionToken, expectedSanitizedUrl)` 双因子检索临时 SMB 会话，
     * 绝不跨会话按 URL 模糊匹配，杜绝匿名会话借用先前会话的 SMB 凭据。
     */
    fun getEphemeralSmb(
        token: String?,
        expectedSanitizedUrl: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): EphemeralDirectSource.Smb? {
        val smb = get(token, nowMs)?.ephemeralDirectSource as? EphemeralDirectSource.Smb ?: return null
        if (!expectedSanitizedUrl.isNullOrBlank() && smb.sanitizedUrl != expectedSanitizedUrl) {
            return null
        }
        return smb
    }

    /**
     * 在同一临时 SMB 会话内解析同共享目标（主集或严格同 `(host, port, share)` 的队列分集）：
     * - 严格校验 token 归属；
     * - 队列分集必须无冲突内嵌凭据、严格同 `(normalizedHost, port, share)` 且无路径穿越。
     */
    fun resolveEphemeralSmbTarget(
        token: String?,
        targetUrl: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): EphemeralDirectSource.Smb? {
        val smb = get(token, nowMs)?.ephemeralDirectSource as? EphemeralDirectSource.Smb ?: return null
        val rawTarget = targetUrl?.trim().orEmpty()
        // 严禁在解析前 stripUrlSecrets 短路：确保带冲突内嵌凭据的同路径 URL 必走 hasInlineCredentials 拒绝
        if (rawTarget.isEmpty() || rawTarget == smb.sanitizedUrl) {
            return smb
        }
        val parsed = DirectNetworkUriParser.parse(rawTarget) as? ParsedDirectNetworkUri.Smb ?: return null
        if (parsed.hasInlineCredentials) return null
        val mainParsed = DirectNetworkUriParser.parse(smb.sanitizedUrl) as? ParsedDirectNetworkUri.Smb ?: return null
        if (parsed.normalizedHost != mainParsed.normalizedHost ||
            parsed.port != mainParsed.port ||
            !parsed.share.equals(mainParsed.share, ignoreCase = true)
        ) {
            return null
        }
        return EphemeralDirectSource.Smb(
            connection = smb.connection,
            relativePath = parsed.relativePath,
            sanitizedUrl = parsed.sanitizedUrl,
        )
    }

    /**
     * 在同一临时 WebDAV 会话内解析同目录目标（主集或严格同源同父目录的队列分集）：
     * - 严格校验 token 归属；
     * - 队列分集必须无冲突内嵌凭据、严格同 `(scheme, host, port)` 且位于同一规范化父目录内。
     */
    fun resolveEphemeralWebDavTarget(
        token: String?,
        targetUrl: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): EphemeralDirectSource.WebDav? {
        val dav = get(token, nowMs)?.ephemeralDirectSource as? EphemeralDirectSource.WebDav ?: return null
        val rawTarget = targetUrl?.trim().orEmpty()
        // 严禁先 stripUrlSecrets 短路：确保冲突内嵌凭据与不同 query 分集（如 ?id=2）均走完整解析与校验
        if (rawTarget.isEmpty() ||
            rawTarget == dav.playbackUrl ||
            (rawTarget == dav.sanitizedUrl && dav.playbackUrl == dav.sanitizedUrl)
        ) {
            return dav
        }
        val parsed = DirectNetworkUriParser.parse(rawTarget) as? ParsedDirectNetworkUri.WebDavOrHttpAuth ?: return null
        if (parsed.hasInlineCredentials) return null
        val mainParsed = DirectNetworkUriParser.parse(dav.sanitizedUrl) as? ParsedDirectNetworkUri.WebDavOrHttpAuth ?: return null
        if (parsed.httpScheme != mainParsed.httpScheme ||
            parsed.normalizedHost != mainParsed.normalizedHost ||
            parsed.port != mainParsed.port
        ) {
            return null
        }
        val mainParent = mainParsed.normalizedPath.substringBeforeLast('/', "")
        val candParent = parsed.normalizedPath.substringBeforeLast('/', "")
        if (candParent != mainParent) return null
        return dav.copy(
            playbackUrl = parsed.playbackUrl,
            sanitizedUrl = parsed.sanitizedUrl,
        )
    }

    /** 构造带临时会话 token 隔离前缀的外部 SMB 内存态 mediaKey（零凭据、不落盘）。 */
    fun buildEphemeralSmbMediaKey(token: String, sanitizedUrl: String): String =
        "$EPHEMERAL_SMB_KEY_PREFIX$token:$sanitizedUrl"

    /** 从临时 SMB 内存态 mediaKey 解析出 `(launchSessionToken, sanitizedUrl)`。 */
    fun parseEphemeralSmbMediaKey(mediaKey: String?): Pair<String, String>? {
        if (mediaKey.isNullOrBlank() || !mediaKey.startsWith(EPHEMERAL_SMB_KEY_PREFIX)) return null
        val rest = mediaKey.removePrefix(EPHEMERAL_SMB_KEY_PREFIX)
        val sep = rest.indexOf(':')
        if (sep <= 0 || sep >= rest.lastIndex) return null
        val token = rest.substring(0, sep)
        val url = rest.substring(sep + 1)
        return token to url
    }

    private const val EPHEMERAL_SMB_KEY_PREFIX = "extsmb:"
    const val STAGING_ROOT_DIR_NAME = "ext_launch_staging"

    /**
     * 启动期清理非活跃孤儿暂存目录（防止进程被 SIGKILL/OOM 强杀后，最多 16 MiB 外部弹幕永久残留闪存）。
     * 严格跳过当前内存注册表中仍活跃会话的目录。
     */
    fun clearInactiveStagingCache(cacheDir: File) {
        val root = File(cacheDir, STAGING_ROOT_DIR_NAME)
        if (!root.isDirectory) return
        val activeCanonicalPaths = synchronized(lock) {
            sessions.values.mapNotNull { s ->
                s.tempStagingDir?.let { runCatching { it.canonicalPath }.getOrNull() }
            }.toSet()
        }
        val children = root.listFiles() ?: return
        for (child in children) {
            val canonical = runCatching { child.canonicalPath }.getOrNull()
            if (canonical != null && canonical in activeCanonicalPaths) continue
            runCatching { child.deleteRecursively() }
        }
    }

    fun release(token: String?) {
        if (token.isNullOrBlank()) return
        val removed = synchronized(lock) { sessions.remove(token) }
        removed?.cleanupStagingDir()
    }

    fun clearAllForTesting() {
        val all = synchronized(lock) {
            val copy = sessions.values.toList()
            sessions.clear()
            copy
        }
        all.forEach { it.cleanupStagingDir() }
    }

    private fun evictExpiredLocked(nowMs: Long, evicted: MutableList<ExternalLaunchSession>) {
        val it = sessions.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (nowMs - entry.value.createdAtMs > SESSION_TTL_MS) {
                evicted += entry.value
                it.remove()
            }
        }
    }
}
