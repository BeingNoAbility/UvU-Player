package io.github.beingnoability.uvuplayer.ui.recent

import android.content.Context
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistryStore
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class SourceBadgePresentation(
    val label: String,
    val providerMissing: Boolean,
)

internal fun resolveSourceBadgePresentation(
    context: Context,
    providerId: String,
    findProvider: (String) -> MediaSourceProvider? = MediaSourceRegistry::find,
): SourceBadgePresentation {
    val provider = findProvider(providerId)
    return if (provider != null) {
        SourceBadgePresentation(label = provider.resolveDisplayName(context), providerMissing = false)
    } else {
        SourceBadgePresentation(
            label = context.localizedStringOrFallback(
                R.string.ui_recent_plugin_not_installed,
                "Plugin not installed ($providerId)",
                providerId,
            ),
            providerMissing = true,
        )
    }
}

// Pure-JVM overload retained for existing unit tests; UI always calls resolveSourceBadgePresentation(context, ...).
internal fun resolveSourceBadgePresentation(
    providerId: String,
    findProvider: (String) -> MediaSourceProvider? = MediaSourceRegistry::find,
): SourceBadgePresentation {
    val provider = findProvider(providerId)
    return if (provider != null) {
        SourceBadgePresentation(label = provider.displayName, providerMissing = false)
    } else {
        SourceBadgePresentation(label = "Plugin not installed ($providerId)", providerMissing = true)
    }
}

internal sealed interface RecentRecordLaunchResult {
    data class Ready(val media: PlayableMedia) : RecentRecordLaunchResult
    data class Unavailable(val message: String) : RecentRecordLaunchResult
}

internal suspend fun prepareRecentRecordLaunch(
    context: Context,
    record: PlaybackRecord,
    registry: MediaSourceRegistryStore? = null,
): RecentRecordLaunchResult = prepareRecentRecordLaunchInternal(
    record = record,
    registry = registry,
    context = context,
) { provider, req ->
    provider.validateRecentLaunch(context, req)
}

internal suspend fun prepareRecentRecordLaunch(
    record: PlaybackRecord,
    registry: MediaSourceRegistryStore? = null,
    prepareWithProvider: suspend (MediaSourceProvider, PlaybackPrepareRequest) -> PreparedPlaybackTarget,
): RecentRecordLaunchResult = prepareRecentRecordLaunchInternal(
    record = record,
    registry = registry,
    context = null,
    prepareWithProvider = prepareWithProvider,
)

private suspend fun prepareRecentRecordLaunchInternal(
    record: PlaybackRecord,
    registry: MediaSourceRegistryStore? = null,
    context: Context? = null,
    prepareWithProvider: suspend (MediaSourceProvider, PlaybackPrepareRequest) -> PreparedPlaybackTarget,
): RecentRecordLaunchResult {
    val provider = if (registry != null) {
        registry.find(record.source_kind)
    } else {
        MediaSourceRegistry.find(record.source_kind)
    } ?: return RecentRecordLaunchResult.Unavailable(
        context?.localizedStringOrFallback(
            R.string.ui_recent_plugin_missing_error,
            "Source plugin not installed (${record.source_kind}); cannot play this history item",
            record.source_kind,
        ) ?: "Source plugin not installed (${record.source_kind}); cannot play this history item",
    )

    val prepared = runSuspendCatching {
        withContext(Dispatchers.IO) {
            prepareWithProvider(
                provider,
                PlaybackPrepareRequest(
                    url = record.url.ifBlank { record.content_uri.orEmpty() },
                    providerId = record.source_kind,
                    contentUri = record.content_uri,
                    mediaKey = record.media_key,
                    title = record.title,
                ),
            )
        }
    }.getOrElse { err ->
        val providerName = context?.let { provider.resolveDisplayName(it) } ?: provider.displayName
        return RecentRecordLaunchResult.Unavailable(
            err.message ?: (
                context?.localizedStringOrFallback(
                    R.string.ui_recent_prepare_failed,
                    "Failed to prepare $providerName playback",
                    providerName,
                ) ?: "Failed to prepare $providerName playback"
                ),
        )
    }

    return RecentRecordLaunchResult.Ready(
        PlayableMedia(
            // 始终把规范 recordUrl 交给 PlayerActivity，由 EpisodeLoader 唯一一次做 302 展开，彻底杜绝 OpenList 二次探测 401
            url = prepared.recordUrl.ifBlank { prepared.url },
            headers = prepared.headers,
            title = record.title,
            sourceKind = prepared.sourceKind,
            providerId = prepared.providerId,
            contentUri = prepared.contentUri,
            mediaKey = prepared.mediaKey ?: record.media_key,
            fileSizeBytes = prepared.fileSizeBytes,
        ),
    )
}

/** 选择 Phone Hero 卡展示记录：优先首条未看完记录，全部已看完则取最新一条。 */
internal fun selectHeroContinueRecord(records: List<PlaybackRecord>): PlaybackRecord? {
    if (records.isEmpty()) return null
    return records.firstOrNull { it.is_completed == 0L && it.watch_progress < 0.95 } ?: records.first()
}
