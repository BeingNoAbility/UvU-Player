package io.github.beingnoability.uvuplayer.ui.components

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import io.github.beingnoability.uvuplayer.core.text.PlayerCjkLexicon
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.VIDEO_EXTENSIONS
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback

/**
 * 清洗视频展示标题：
 * - 先安全解码 URL 百分号编码（保留 `+`）；
 * - 复用 `VideoFileFilter.kt` 全集 18 种视频扩展名精准剥离末尾后缀，完整保留标题中间的点号（如 `Re.Zero.S02E01`）。
 */
fun cleanMediaDisplayTitle(rawName: String): String {
    val trimmed = rawName.trim()
    if (trimmed.isEmpty()) return ""
    val decoded = if ('%' in trimmed) decodeUrlComponentPreservingPlus(trimmed) else trimmed
    val dot = decoded.lastIndexOf('.')
    if (dot > 0 && dot < decoded.length - 1) {
        val ext = decoded.substring(dot + 1).lowercase()
        if (ext in VIDEO_EXTENSIONS) {
            val stripped = decoded.substring(0, dot).trim()
            if (stripped.isNotEmpty()) return stripped
        }
    }
    return decoded
}

private val OVERLAY_BRACKET_REGEX = Regex("""\[([^\[\]]+)\]""")
private val OVERLAY_EPISODE_ONLY_REGEX = Regex("""^(?:EP?|第)?0*(\d{1,4})(?:v\d+)?(?:集|话|話)?$""", RegexOption.IGNORE_CASE)
private val OVERLAY_TECH_TAG_REGEX = Regex(
    """(?i)^(4k|8k|2160p|1080p|720p|480p|hdr10\+?|hdr|dv|dovi|sdr|hi10p?|10bit|8bit|bdrip|webrip|web-?dl|remux|bluray|blu-?ray|dvdrip|x264|x265|h\.?264|h\.?265|hevc|avc|av1|flac|aac|ac3|eac3|ddp|dts|truehd|atmos|opus|ma10p|chs|cht|gb|big5|sc|tc|jp|jpsc|jptc|sub|raws?|vcb-?studio|dbd-?raws|ani|lolihouse|nekomoe|airota|beansub|fzsd|mawen1250|ank-raws|reinforce|snow-raws|subpig|[0-9a-f]{8})$"""
)

private fun isOverlayTechOrGroupTag(token: String, isFirstBracket: Boolean, hasOutsideText: Boolean): Boolean {
    val trimmed = token.trim()
    if (trimmed.isEmpty()) return true
    if (OVERLAY_TECH_TAG_REGEX.matches(trimmed)) return true
    val parts = trimmed.split(Regex("""[\s_\-&+/,]+""")).filter { it.isNotEmpty() }
    if (parts.isNotEmpty() && parts.all { OVERLAY_TECH_TAG_REGEX.matches(it) }) return true
    if (isFirstBracket && hasOutsideText && trimmed.length <= 28 && !(trimmed.length > 8 && PlayerCjkLexicon.containsCjkIdeograph(trimmed))) {
        // 首方括号且括号外已有正文（如 `[VCB-Studio]Ghost in the Shell...`）视为发布组标签
        return true
    }
    return false
}

/**
 * 播放器顶栏专用标题清洗（不改动 [cleanMediaDisplayTitle]，保障文件浏览器与单测零回归）：
 * - 去除发布组、分辨率、编码、字幕语言等方括号技术标签；
 * - 保留 `[01]` 等集号标记；
 * - 对全方括号片名（如 `[DBD-Raws][4K_HDR][铃芽之旅][2160P]`）自动救回真实片名。
 */
fun cleanPlayerOverlayTitle(rawName: String): String {
    val base = cleanMediaDisplayTitle(rawName)
    if (base.isEmpty()) return ""
    val matches = OVERLAY_BRACKET_REGEX.findAll(base).toList()
    if (matches.isEmpty()) return base

    val outsideText = OVERLAY_BRACKET_REGEX.replace(base, " ")
        .replace(Regex("""\s+"""), " ")
        .trim()
        .trim('-', '_', '·', ' ')

    var episodeToken: String? = null
    val rescuedCandidates = mutableListOf<String>()
    matches.forEachIndexed { idx, match ->
        val inner = match.groupValues[1].trim()
        val epMatch = OVERLAY_EPISODE_ONLY_REGEX.matchEntire(inner)
        if (epMatch != null) {
            if (episodeToken == null) episodeToken = epMatch.groupValues[1].padStart(2, '0')
        } else if (!isOverlayTechOrGroupTag(inner, isFirstBracket = idx == 0, hasOutsideText = outsideText.isNotEmpty())) {
            rescuedCandidates += inner
        }
    }

    val coreTitle = when {
        outsideText.isNotEmpty() -> outsideText
        rescuedCandidates.isNotEmpty() -> {
            // 若首个方括号是纯英文发布组且后面还有非技术标签，跳过首组取真实片名
            val filtered = if (rescuedCandidates.size > 1 && !PlayerCjkLexicon.containsCjkIdeograph(rescuedCandidates.first())) {
                rescuedCandidates.drop(1)
            } else {
                rescuedCandidates
            }
            filtered.joinToString(" ").trim()
        }
        else -> base
    }
    if (coreTitle.isBlank()) return base
    val ep = episodeToken
    return if (ep != null && !coreTitle.contains(ep)) {
        "$coreTitle · $ep"
    } else {
        coreTitle
    }
}

/**
 * 清洗媒体源副标题：
 * - 剥离冗长 `file:///storage/emulated/0/` 前缀；
 * - 将 SAF `content://com.android.externalstorage.documents/tree/primary%3A...` 解码为可读 `内部存储/...`；
 * - 剥离 WebDAV 冗余 `http://`/`https://` 协议头与末尾斜杠；
 * - 清洗 SMB `smb://` 前缀。
 */
fun formatCleanSourceSubtitle(
    context: Context,
    providerId: String,
    rawSubtitle: String,
): String = formatCleanSourceSubtitleInternal(
    providerId = providerId,
    rawSubtitle = rawSubtitle,
    internalStorageLabel = context.localizedStringOrFallback(R.string.ui_storage_internal, "Internal storage"),
    volumeLabel = { volume ->
        context.localizedStringOrFallback(R.string.ui_storage_volume, "Storage ($volume)", volume)
    },
)

fun formatCleanSourceSubtitle(
    providerId: String,
    rawSubtitle: String,
): String = formatCleanSourceSubtitleInternal(
    providerId = providerId,
    rawSubtitle = rawSubtitle,
    internalStorageLabel = "Internal storage",
    volumeLabel = { volume -> "Storage ($volume)" },
)

private fun formatCleanSourceSubtitleInternal(
    providerId: String,
    rawSubtitle: String,
    internalStorageLabel: String,
    volumeLabel: (String) -> String,
): String {
    val raw = rawSubtitle.trim()
    if (raw.isEmpty()) return ""

    // 1. Android SAF tree/document URI
    if (raw.startsWith("content://", ignoreCase = true)) {
        val treeToken = when {
            "/tree/" in raw -> raw.substringAfter("/tree/").substringBefore("/document/")
            "/document/" in raw -> raw.substringAfter("/document/")
            else -> ""
        }
        if (treeToken.isNotBlank()) {
            val decoded = decodeUrlComponentPreservingPlus(treeToken)
            val colonIdx = decoded.indexOf(':')
            if (colonIdx >= 0) {
                val volume = decoded.substring(0, colonIdx)
                val rel = decoded.substring(colonIdx + 1).trimStart('/')
                val prefix = if (volume.equals("primary", ignoreCase = true)) internalStorageLabel else volumeLabel(volume)
                return if (rel.isEmpty()) prefix else "$prefix/$rel"
            }
            return decoded
        }
        return decodeUrlComponentPreservingPlus(raw)
    }

    // 2. Local file:// or /storage/emulated/0 paths
    val withoutFileScheme = if (raw.startsWith("file://", ignoreCase = true)) {
        decodeUrlComponentPreservingPlus(raw.replaceFirst(Regex("(?i)^file://"), ""))
    } else {
        raw
    }
    if (withoutFileScheme == "/storage/emulated/0" || withoutFileScheme.startsWith("/storage/emulated/0/")) {
        val rel = withoutFileScheme.removePrefix("/storage/emulated/0").trimStart('/')
        return if (rel.isEmpty()) internalStorageLabel else "$internalStorageLabel/$rel"
    }

    // 3. WebDAV / HTTP(S)
    if (providerId.equals("WEBDAV", ignoreCase = true) ||
        raw.startsWith("https://", ignoreCase = true) ||
        raw.startsWith("http://", ignoreCase = true)
    ) {
        val stripped = raw
            .replaceFirst(Regex("(?i)^https?://"), "")
            .trimEnd('/')
        return decodeUrlComponentPreservingPlus(stripped)
    }

    // 4. SMB
    if (providerId.equals("SMB", ignoreCase = true) || raw.startsWith("smb://", ignoreCase = true)) {
        return raw.replaceFirst(Regex("(?i)^smb://"), "").trimStart('/').trimEnd('/')
    }

    return if ('%' in withoutFileScheme) decodeUrlComponentPreservingPlus(withoutFileScheme) else withoutFileScheme
}

/** 判断记录是否达到「已看完」阈值（>= 95% 或 >= 5 分钟长片剩余不足 30 秒）。 */
fun isMediaWatched(
    positionMs: Long,
    durationMs: Long,
): Boolean {
    if (durationMs <= 0L) return false
    val pos = positionMs.coerceAtLeast(0L)
    val remainingMs = (durationMs - pos).coerceAtLeast(0L)
    val progress = pos.toDouble() / durationMs.toDouble()
    return progress >= 0.95 || (durationMs >= 5 * 60_000L && remainingMs < 30_000L)
}

/** 格式化剩余播放时长（随当前语言动态解析）。 */
fun formatRemainingTime(
    context: Context,
    positionMs: Long,
    durationMs: Long,
): String {
    if (durationMs <= 0L) return ""
    val pos = positionMs.coerceAtLeast(0L)
    val remainingMs = (durationMs - pos).coerceAtLeast(0L)
    if (isMediaWatched(positionMs, durationMs)) {
        return context.localizedStringOrFallback(R.string.ui_remaining_watched, "Watched")
    }
    if (remainingMs < 60_000L) {
        return context.localizedStringOrFallback(R.string.ui_remaining_less_than_min, "< 1 min left")
    }
    val totalMinutes = ((remainingMs + 30_000L) / 60_000L).coerceAtLeast(1L)
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return when {
        hours > 0L && minutes > 0L -> context.localizedStringOrFallback(
            R.string.ui_remaining_hours_mins,
            "${hours}h ${minutes}m left",
            hours,
            minutes,
        )
        hours > 0L -> context.localizedStringOrFallback(
            R.string.ui_remaining_hours,
            "${hours}h left",
            hours,
        )
        else -> context.localizedStringOrFallback(
            R.string.ui_remaining_mins,
            "$minutes min left",
            minutes,
        )
    }
}

/** 纯 JVM 格式化剩余播放时长回退。 */
fun formatRemainingTime(
    positionMs: Long,
    durationMs: Long,
): String {
    if (durationMs <= 0L) return ""
    val pos = positionMs.coerceAtLeast(0L)
    val remainingMs = (durationMs - pos).coerceAtLeast(0L)
    if (isMediaWatched(positionMs, durationMs)) {
        return "Watched"
    }
    if (remainingMs < 60_000L) {
        return "< 1 min left"
    }
    val totalMinutes = ((remainingMs + 30_000L) / 60_000L).coerceAtLeast(1L)
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return when {
        hours > 0L && minutes > 0L -> "${hours}h ${minutes}m left"
        hours > 0L -> "${hours}h left"
        else -> "$minutes min left"
    }
}

/** 格式化目录摘要条（随当前语言动态解析）。 */
fun formatBrowserDirectorySummary(
    context: Context,
    videoCount: Int,
    folderCount: Int,
): String = buildList {
    if (videoCount > 0) {
        add(
            if (videoCount == 1) {
                context.localizedStringOrFallback(R.string.ui_browser_summary_video_one, "1 video")
            } else {
                context.localizedStringOrFallback(R.string.ui_browser_summary_videos, "$videoCount videos", videoCount)
            },
        )
    }
    if (folderCount > 0) {
        add(
            if (folderCount == 1) {
                context.localizedStringOrFallback(R.string.ui_browser_summary_folder_one, "1 folder")
            } else {
                context.localizedStringOrFallback(R.string.ui_browser_summary_folders, "$folderCount folders", folderCount)
            },
        )
    }
}.joinToString(" · ")

/** 纯 JVM 目录摘要条格式化回退。 */
fun formatBrowserDirectorySummary(
    videoCount: Int,
    folderCount: Int,
): String = buildList {
    if (videoCount > 0) add(if (videoCount == 1) "1 video" else "$videoCount videos")
    if (folderCount > 0) add(if (folderCount == 1) "1 folder" else "$folderCount folders")
}.joinToString(" · ")

/** 协议专属 40dp Tonal 圆角图标徽标，清晰区分本地 / WebDAV / SMB / 外部媒体。 */
@Composable
fun UvUProtocolIconBadge(
    providerId: String,
    modifier: Modifier = Modifier,
    isDirectory: Boolean = false,
    size: Dp = 40.dp,
) {
    val normalized = providerId.uppercase()
    val containerColor = when (normalized) {
        "LOCAL" -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
        "WEBDAV" -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.78f)
        "SMB" -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.78f)
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val iconTint = when (normalized) {
        "LOCAL" -> MaterialTheme.colorScheme.onPrimaryContainer
        "WEBDAV" -> MaterialTheme.colorScheme.onSecondaryContainer
        "SMB" -> MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val iconVector = when (normalized) {
        "LOCAL" -> Icons.Rounded.Folder
        "WEBDAV" -> Icons.Rounded.Cloud
        "SMB" -> Icons.Rounded.Dns
        else -> if (isDirectory) Icons.Rounded.FolderOpen else Icons.Rounded.PlayCircle
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(12.dp))
            .background(containerColor),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = iconVector,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(size * 0.55f),
        )
    }
}
