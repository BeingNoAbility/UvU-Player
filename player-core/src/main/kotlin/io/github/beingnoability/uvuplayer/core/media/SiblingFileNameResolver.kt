package io.github.beingnoability.uvuplayer.core.media

import android.content.ContentResolver
import android.provider.OpenableColumns
import androidx.core.net.toUri
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus

/**
 * 统一同目录文件名解析器（纯 JVM 核心方法 + Android ContentResolver 辅助）：
 * - 先剥 `?query` / `#fragment` 再做单次解码，并严格剔除 `/`、`\`、`..` 与控制字符；
 * - 优先从真实文件路径、网络 URL 末段或 `OpenableColumns.DISPLAY_NAME` 提取真实文件名，
 *   最后才回退调用方传入的美化显示标题（`fallbackTitle`），根治外部美化标题导致的同目录字幕与旁挂弹幕失配。
 */
object SiblingFileNameResolver {

    /** 统一解析同目录匹配用的真实文件名（绝不包含路径分隔符或查询令牌）。 */
    fun resolveSiblingFileName(
        playUrl: String?,
        contentUri: String?,
        fallbackTitle: String?,
        contentResolver: ContentResolver? = null,
    ): String {
        val fromContentResolver = if (!contentUri.isNullOrBlank() && contentResolver != null &&
            contentUri.startsWith("content://", ignoreCase = true)
        ) {
            queryDisplayName(contentResolver, contentUri)?.let(::sanitizeFileNameCandidate)
        } else {
            null
        }
        if (!fromContentResolver.isNullOrBlank() && hasPlausibleExtension(fromContentResolver)) {
            return fromContentResolver
        }

        val fromUrl = extractFileNameFromUrlOrPath(playUrl)
        if (!fromUrl.isNullOrBlank() && hasPlausibleExtension(fromUrl)) {
            return fromUrl
        }

        val fromContentUriSegment = extractFileNameFromUrlOrPath(contentUri)
        if (!fromContentUriSegment.isNullOrBlank() && hasPlausibleExtension(fromContentUriSegment)) {
            return fromContentUriSegment
        }

        val cleanFallback = sanitizeFileNameCandidate(fallbackTitle)
        if (!cleanFallback.isNullOrBlank()) {
            return cleanFallback
        }
        return fromContentResolver ?: fromUrl ?: fromContentUriSegment ?: ""
    }

    /** 纯 JVM 可测试：从本地路径、`file://`、`http(s)://`、`smb://` 或 `content://` 末段提取单次解码后的干净文件名。 */
    fun extractFileNameFromUrlOrPath(rawUrlOrPath: String?): String? {
        val raw = rawUrlOrPath?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val clean = ExternalUriSecurityPolicy.stripUrlSecrets(raw)
        val pathPart = when {
            clean.contains("://") -> {
                val afterScheme = clean.substringAfter("://")
                val slashIdx = afterScheme.indexOf('/')
                if (slashIdx >= 0) afterScheme.substring(slashIdx) else ""
            }
            else -> clean
        }
        if (pathPart.isBlank()) return null
        val rawLast = pathPart.trimEnd('/').substringAfterLast('/', "")
        if (rawLast.isBlank()) return null
        val decoded = decodeUrlComponentPreservingPlus(rawLast)
        // 处理 SAF documentId 形式（如 primary:Movies/ep01.mkv 解码后含 `/` 或 `:`）
        val tail = decoded.substringAfterLast('/').substringAfterLast(':')
        return sanitizeFileNameCandidate(tail)
    }

    internal fun sanitizeFileNameCandidate(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed == "." || trimmed == "..") return null
        if ('/' in trimmed || '\\' in trimmed || '\u0000' in trimmed) return null
        if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
        return trimmed
    }

    private fun hasPlausibleExtension(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot >= name.lastIndex) return false
        val ext = name.substring(dot + 1)
        return ext.length in 1..6 && ext.all { it.isLetterOrDigit() }
    }

    private fun queryDisplayName(resolver: ContentResolver, rawUri: String): String? = runCatching {
        val uri = rawUri.toUri()
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
    }.getOrNull()
}
