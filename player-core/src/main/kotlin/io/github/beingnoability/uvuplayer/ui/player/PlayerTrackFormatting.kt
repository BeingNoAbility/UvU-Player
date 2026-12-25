package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.TrackInfo
import io.github.beingnoability.uvuplayer.core.text.PlayerCjkLexicon

/** 统一归一化 Media3 MIME 尾段、外挂后缀与 MPV/FFmpeg 原始轨道编码名，输出紧凑可读格式徽标。 */
internal fun formatTrackCodecBadge(codec: String?): String? {
    val raw = codec?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    val normalized = raw.substringAfterLast('/')
    return when (normalized) {
        "x-ssa", "x-ass", "ass", "ssa" -> "ASS"
        "x-subrip", "subrip", "srt" -> "SRT"
        "vtt", "webvtt" -> "VTT"
        "pgs", "hdmv_pgs_subtitle", "sup", "x-pgs" -> "PGS"
        "dvbsub", "dvb_subtitle", "dvbsubs" -> "DVB"
        "vobsub", "dvd_subtitle", "dvdsub", "idx" -> "VobSub"
        "tx3g", "mov_text", "ttml", "ttml+xml" -> "TXT"
        "eac3", "e-ac-3", "eac3-joc", "ec-3" -> "EAC3"
        "ac3", "ac-3" -> "AC3"
        "truehd", "true-hd", "mlp" -> "TrueHD"
        "dts", "vnd.dts", "vnd.dts.hd", "dca" -> "DTS"
        "aac", "mp4a-latm", "mp4a" -> "AAC"
        "flac" -> "FLAC"
        "opus" -> "Opus"
        "vorbis" -> "Vorbis"
        "alac" -> "ALAC"
        "mpeg", "mp3" -> "MP3"
        "raw" -> "PCM"
        else -> when {
            normalized.startsWith("pcm_") -> "PCM"
            normalized.startsWith("dts") -> "DTS"
            normalized.length in 2..8 && normalized.all { it.isLetterOrDigit() || it == '-' } ->
                normalized.uppercase()
            else -> null
        }
    }
}

internal fun trackLabel(context: Context, track: TrackInfo): String = buildTrackLabel(
    track = track,
    externalLabel = context.localizedStringOrFallback(R.string.player_track_external, "External"),
    fallbackTrackLabel = { id -> context.localizedStringOrFallback(R.string.player_track_fallback, "Track $id", id) },
)

internal fun trackLabel(track: TrackInfo): String = buildTrackLabel(
    track = track,
    externalLabel = "External",
    fallbackTrackLabel = { id -> "Track $id" },
)

private fun buildTrackLabel(
    track: TrackInfo,
    externalLabel: String,
    fallbackTrackLabel: (Int) -> String,
): String = buildString {
    val decodedTitle = track.title?.let { raw ->
        if (track.external && '%' in raw) decodeUrlComponentPreservingPlus(raw) else raw
    }
    decodedTitle?.let { append(it) }
    track.lang?.takeIf { it.isNotBlank() }?.let { lang ->
        if (isNotEmpty()) append(" · ")
        append(lang)
    }
    val badge = formatTrackCodecBadge(track.codec)
    if (badge != null && (decodedTitle == null || !titleContainsCodecBadge(decodedTitle, badge))) {
        if (isNotEmpty()) append(" · ")
        append(badge)
    }
    if (track.external) {
        if (isNotEmpty()) append(" · ")
        append(externalLabel)
    }
    if (isEmpty()) append(fallbackTrackLabel(track.id))
}

private fun titleContainsCodecBadge(title: String, badge: String): Boolean {
    val pattern = Regex("(?<![A-Za-z0-9])${Regex.escape(badge)}(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
    return pattern.containsMatchIn(title)
}

internal fun formatSpeed(speed: Float): String =
    if (speed == 1f) "1x" else "${"%.2f".format(speed).trimEnd('0').trimEnd('.')}x"

internal fun friendlyError(context: Context, error: String): Pair<String, String?> {
    MediaSourceRegistry.allProviders().firstNotNullOfOrNull { it.formatPlaybackError(context, error) }?.let { return it }
    return resolveFriendlyError(
        error = error,
        str = { resId, fallback -> context.localizedStringOrFallback(resId, fallback) },
    )
}

internal fun friendlyError(error: String): Pair<String, String?> {
    MediaSourceRegistry.allProviders().firstNotNullOfOrNull { it.formatPlaybackError(error) }?.let { return it }
    return resolveFriendlyError(
        error = error,
        str = { _, fallback -> fallback },
    )
}

private inline fun resolveFriendlyError(
    error: String,
    str: (resId: Int, fallback: String) -> String,
): Pair<String, String?> {
    val e = error.lowercase()
    return when {
        PlayerCjkLexicon.containsAnyToken(e, PlayerCjkLexicon.PLAYER_ERR_NETWORK_TOKENS) ->
            str(R.string.player_err_network_title, "Network connection failed") to
                str(R.string.player_err_network_hint, "Check your network or whether the server is reachable")
        PlayerCjkLexicon.containsAnyToken(e, PlayerCjkLexicon.PLAYER_ERR_PERMISSION_TOKENS) ->
            str(R.string.player_err_permission_title, "Access denied") to
                str(R.string.player_err_permission_hint, "Incorrect credentials, or the server refused access to this file")
        PlayerCjkLexicon.containsAnyToken(e, PlayerCjkLexicon.PLAYER_ERR_MISSING_FILE_TOKENS) ->
            str(R.string.player_err_missing_file_title, "Media file not found; it may have been moved or deleted") to
                str(R.string.player_err_missing_file_hint, "Verify the file path or go back and select another file")
        PlayerCjkLexicon.containsAnyToken(e, PlayerCjkLexicon.PLAYER_ERR_NOT_FOUND_TOKENS) ->
            str(R.string.player_err_not_found_title, "File not found") to
                str(R.string.player_err_not_found_hint, "The URL has expired or the path is invalid")
        PlayerCjkLexicon.containsAnyToken(e, PlayerCjkLexicon.PLAYER_ERR_TLS_TOKENS) ->
            str(R.string.player_err_tls_title, "HTTPS certificate verification failed") to
                str(
                    R.string.player_err_tls_hint,
                    "Enable self-signed HTTPS certificates under Media Sources → Edit WebDAV connection, then retry",
                )
        PlayerCjkLexicon.containsAnyToken(e, PlayerCjkLexicon.PLAYER_ERR_LOAD_FAILED_TOKENS) ->
            str(R.string.player_err_load_failed_title, "Unable to load video") to
                str(R.string.player_err_load_failed_hint, "Unsupported format, expired link, or server rejected the request")
        PlayerCjkLexicon.containsAnyToken(e, PlayerCjkLexicon.PLAYER_ERR_ENGINE_INIT_TOKENS) ->
            str(R.string.player_err_engine_init_title, "Playback engine failed to start") to
                str(
                    R.string.player_err_engine_init_hint,
                    "Try restarting the app. If this persists, enable logs to report the issue.",
                )
        else -> str(R.string.player_err_generic_title, "Playback failed") to null
    }
}
