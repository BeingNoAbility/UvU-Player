package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import io.github.beingnoability.uvuplayer.core.media.ExternalMediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.SiblingFileNameResolver
import io.github.beingnoability.uvuplayer.core.media.SiblingMediaContext
import io.github.beingnoability.uvuplayer.core.player.SwitchablePlaybackEngine
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.extension.DefaultSessionSignalBus
import io.github.beingnoability.uvuplayer.extension.ExtensionMediaInfo
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.ExtensionSubtitleText
import io.github.beingnoability.uvuplayer.extension.MediaFingerprintResult
import io.github.beingnoability.uvuplayer.extension.MediaPlaybackContext
import io.github.beingnoability.uvuplayer.extension.MediaWindowStreamer
import io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag
import io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.extension.SessionSignalBus
import io.github.beingnoability.uvuplayer.extension.StreamPrefixHashProvider
import io.github.beingnoability.uvuplayer.extension.sanitizeExtensionHttpHeaders
import io.github.beingnoability.uvuplayer.platform.LogLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import java.util.concurrent.ConcurrentHashMap

/**
 * 扩展插件会话桥接器：负责初始化 [PlayerExtensionHost]、构建脱敏 [MediaPlaybackContext] 与
 * 单飞指纹缓存的 [ExtensionPlayerSession]，并故障隔离地挂载全部已注册插件控制器。
 */
internal class PlayerExtensionSessionBridge(
    private val appContext: Context,
    private val engine: SwitchablePlaybackEngine,
    private val hashProvider: StreamPrefixHashProvider,
) {
    suspend fun attachExtensions(
        prepared: PreparedEpisodeInfo,
        queue: PlaybackQueue? = null,
        persistHistory: Boolean = true,
        hooks: ExtensionAttachHooks,
    ): Map<String, ExtensionSessionController>? {
        PlayerExtensionHost.ensureInitialized {
            SettingsRepositoryProvider.extensionHostServices(appContext)
        }
        if (!PlayerExtensionHost.initialized.value) {
            PlayerExtensionHost.initialized.first { it }
        }
        if (!hooks.isRequestActive()) return null

        val extensions = PlayerExtensionHost.extensions.value
        val mediaContext = buildMediaPlaybackContext(prepared, queue, persistHistory)
        val session = buildExtensionPlayerSession(mediaContext, hooks)
        val created = LinkedHashMap<String, ExtensionSessionController>(extensions.size)
        extensions.forEach { ext ->
            runCatching { ext.createSession(session) }
                .onSuccess { ctrl -> created[ext.id] = ctrl }
                .onFailure { err ->
                    hooks.logger?.appEvent("extension", "Failed to initialize extension session id=${ext.id}: ${err.message}", LogLevel.WARN)
                }
        }
        if (!hooks.isRequestActive()) {
            created.values.forEach { runCatching { it.release() } }
            return null
        }
        return created
    }

    private fun buildExtensionPlayerSession(
        mediaContext: MediaPlaybackContext,
        hooks: ExtensionAttachHooks,
    ): ExtensionPlayerSession {
        val sessionSignalBus = DefaultSessionSignalBus()
        val fingerprintCache = ConcurrentHashMap<String, CompletableDeferred<MediaFingerprintResult?>>()
        return object : ExtensionPlayerSession {
            override val context: Context = appContext
            override val media: MediaPlaybackContext = mediaContext
            override val signalBus: SessionSignalBus = sessionSignalBus
            override suspend fun getOrComputeFingerprint(
                cacheKey: String,
                compute: suspend (MediaWindowStreamer) -> MediaFingerprintResult?,
            ): MediaFingerprintResult? {
                val key = cacheKey.trim()
                if (key.isEmpty()) return compute(mediaContext.streamMediaWindow)
                while (true) {
                    val existing = fingerprintCache[key]
                    if (existing != null) {
                        val awaited = try {
                            existing.await()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                            null
                        }
                        if (awaited != null) return awaited
                        if (fingerprintCache[key] === existing) {
                            fingerprintCache.remove(key, existing)
                        }
                        return null
                    }
                    val created = CompletableDeferred<MediaFingerprintResult?>()
                    if (fingerprintCache.putIfAbsent(key, created) != null) continue
                    try {
                        val computed = compute(mediaContext.streamMediaWindow)
                        if (computed == null) fingerprintCache.remove(key, created)
                        created.complete(computed)
                        return computed
                    } catch (err: Throwable) {
                        fingerprintCache.remove(key, created)
                        created.completeExceptionally(err)
                        throw err
                    }
                }
            }
            override val positionMs: StateFlow<Long> = engine.position
            override val playbackState: StateFlow<PlaybackStatusSnapshot> = hooks.playbackSnapshotFlow
            override val mediaInfo: StateFlow<ExtensionMediaInfo?> = hooks.mediaInfoFlow
            override val seekEvents = hooks.seekEvents
            override val siblingFileNamesFlow: StateFlow<List<String>> = hooks.siblingFileNamesFlow
            override val overlayBrightness: StateFlow<Float> = hooks.overlayBrightnessFlow
            override val isTvDevice: Boolean = hooks.isTvDevice
            override fun seekTo(targetPositionMs: Long) = hooks.onSeekTo(targetPositionMs)
            override fun showToast(message: String) = hooks.onShowToast(message)
            override fun pickLocalExternalFile(mimeTypes: Array<String>, onUriSelected: (String) -> Unit) {
                hooks.onPickLocalFile(mimeTypes, onUriSelected)
            }
            override suspend fun readActiveOrSiblingTextSubtitle(maxBytes: Long): ExtensionSubtitleText? =
                hooks.onReadActiveOrSiblingTextSubtitle(maxBytes)
            override suspend fun attachGeneratedSubtitle(
                displayName: String,
                format: String,
                content: String,
                asSecondary: Boolean,
            ): Boolean = hooks.onAttachGeneratedSubtitle(displayName, format, content, asSecondary)
        }
    }

    private fun buildMediaPlaybackContext(
        prepared: PreparedEpisodeInfo,
        queue: PlaybackQueue?,
        persistHistory: Boolean,
    ): MediaPlaybackContext {
        val mediaIdentityUrl = prepared.recordUrl.ifBlank { prepared.playUrl }
        val currentPlayable = PlayableMedia(
            url = mediaIdentityUrl,
            headers = prepared.headers,
            title = prepared.recordTitle,
            sourceKind = prepared.sourceKind,
            providerId = prepared.providerId,
            contentUri = prepared.contentUri,
            mediaKey = prepared.recordKey,
            fileSizeBytes = prepared.fileSizeBytes,
            metadataBag = prepared.metadataBag,
        )
        // 对 EXTERNAL 签名直链（如 Alist/OpenList/Jellyfin），插件可见的 urlOrPath 保持脱敏 mediaIdentityUrl，
        // 内部流式 16 MiB 前缀哈希使用保留完整查询签名的 prepared.playUrl 发起 Range 请求。
        val streamPlayable = if (prepared.providerId == ExternalMediaSourceProvider.PROVIDER_ID &&
            prepared.playUrl.isNotBlank() &&
            prepared.playUrl != mediaIdentityUrl
        ) {
            currentPlayable.copy(url = prepared.playUrl)
        } else {
            currentPlayable
        }
        val resolvedMetadataBag = prepared.metadataBag?.copy(
            sourceProviderId = prepared.metadataBag.sourceProviderId ?: prepared.providerId,
        ) ?: PlaybackMetadataBag(sourceProviderId = prepared.providerId)
        val siblingFileNames = EpisodeLoader.extractExtensionSiblingNames(queue)
        return MediaPlaybackContext(
            mediaKey = prepared.recordKey,
            fileName = prepared.recordTitle,
            urlOrPath = mediaIdentityUrl,
            stableRemoteKey = prepared.stableRemoteKey,
            sourceKind = prepared.extensionSourceKind,
            fileSizeBytes = prepared.fileSizeBytes,
            contentUri = prepared.contentUri,
            httpHeaders = sanitizeExtensionHttpHeaders(prepared.headers),
            sourceProviderId = prepared.providerId,
            metadataBag = resolvedMetadataBag,
            logicalPath = prepared.logicalPath,
            siblingFileNames = siblingFileNames,
            persistHistory = persistHistory,
            streamMediaWindow = MediaWindowStreamer { offset, maxBytes, onChunk ->
                hashProvider.streamMediaWindow(streamPlayable, offset, maxBytes, onChunk)
            },
            loadSiblingSidecar = { suffixes, maxBytes ->
                val provider = MediaSourceRegistry.find(prepared.providerId)
                val fileNameHint = SiblingFileNameResolver.resolveSiblingFileName(
                    playUrl = prepared.playUrl.ifBlank { prepared.recordUrl },
                    contentUri = prepared.contentUri,
                    fallbackTitle = prepared.playTitle.ifBlank { prepared.recordTitle },
                    contentResolver = appContext.contentResolver,
                )
                val siblingCtx = SiblingMediaContext(
                    mediaKey = prepared.mediaKey ?: prepared.recordKey,
                    contentUri = prepared.contentUri,
                    playUrl = prepared.playUrl,
                    recordUrl = prepared.recordUrl,
                    videoTitle = prepared.playTitle.ifBlank { prepared.recordTitle },
                    fileNameHint = fileNameHint,
                    headers = prepared.headers,
                    allowInsecureTls = prepared.allowInsecureTls,
                    launchSessionToken = prepared.launchSessionToken,
                    fileSizeBytes = prepared.fileSizeBytes,
                )
                provider?.loadSiblingSidecar(appContext, siblingCtx, suffixes, maxBytes)
            },
            externalAttachments = prepared.externalAttachments,
        )
    }
}
