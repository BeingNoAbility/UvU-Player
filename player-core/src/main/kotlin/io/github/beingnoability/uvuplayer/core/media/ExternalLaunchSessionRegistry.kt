package io.github.beingnoability.uvuplayer.core.media

import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.extension.ExternalMediaAttachment
import java.io.File
import java.util.UUID

/** 外部调用方随 Intent 传入的外挂字幕条目（仅驻内存会话）。 */
data class ExternalInitialSubtitle(
    val displayName: String,
    val uriOrPath: String,
    val contentUri: String? = null,
    val enabled: Boolean = false,
    val isRemoteHttp: Boolean = false,
) {
    override fun toString(): String =
        "ExternalInitialSubtitle(displayName=$displayName, enabled=$enabled, isRemoteHttp=$isRemoteHttp)"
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
