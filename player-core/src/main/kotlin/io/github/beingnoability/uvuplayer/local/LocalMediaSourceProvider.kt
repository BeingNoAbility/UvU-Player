package io.github.beingnoability.uvuplayer.local

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.AddSourceChoice
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.MediaSourceEntryItem
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleCandidate
import io.github.beingnoability.uvuplayer.core.media.isVideoFile
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind
import io.github.beingnoability.uvuplayer.extension.MediaWindowReadResult
import io.github.beingnoability.uvuplayer.extension.SidecarFile
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.ui.local.DirectLocalPathDialog
import io.github.beingnoability.uvuplayer.ui.local.LocalBrowserScreen
import io.github.beingnoability.uvuplayer.ui.local.hasOpenDocumentTreeHandler
import io.github.beingnoability.uvuplayer.ui.local.isStorageReadPermissionDeclared
import io.github.beingnoability.uvuplayer.ui.local.safeLaunchDocumentTree
import io.github.beingnoability.uvuplayer.webdav.WebDavFileSorter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI

class LocalMediaSourceProvider(
    private val repositoryProvider: (Context) -> LocalDirectoryRepository = LocalDirectoryRepositoryProvider::get,
) : MediaSourceProvider {

    override val providerId: String = "LOCAL"
    override val displayName: String = "Local"
    override val defaultSourceKind: MediaSourceKind = MediaSourceKind.LOCAL
    override val supportedProviderIds: Set<String> = setOf("LOCAL", "CONTENT_URI")
    override val addChoices: List<AddSourceChoice> = listOf(
        AddSourceChoice(CHOICE_ADD_SAF, "Local Folder (System File Picker)"),
        AddSourceChoice(CHOICE_ADD_DIRECT, "Local / USB Folder Path (No System File Picker)"),
    )

    override fun resolveDisplayName(context: Context): String =
        context.localizedStringOrFallback(R.string.player_source_local, displayName)

    override fun resolveAddChoices(context: Context): List<AddSourceChoice> = buildList {
        add(
            AddSourceChoice(
                CHOICE_ADD_SAF,
                context.localizedStringOrFallback(
                    R.string.player_source_local_choice_saf,
                    "Local Folder (System File Picker)",
                ),
            ),
        )
        val allowDirectEntry = Build.VERSION.SDK_INT < 33 ||
            isStorageReadPermissionDeclared(context) ||
            !hasOpenDocumentTreeHandler(context)
        if (allowDirectEntry) {
            add(
                AddSourceChoice(
                    CHOICE_ADD_DIRECT,
                    context.localizedStringOrFallback(
                        R.string.player_source_local_choice_direct,
                        "Local / USB Folder Path (No System File Picker)",
                    ),
                ),
            )
        }
    }

    override fun matchesLocator(mediaKey: String?, contentUri: String?): Boolean =
        mediaKey?.startsWith("local:") == true || contentUri != null

    override fun resolveRecordKey(target: PreparedPlaybackTarget): String =
        target.mediaKey ?: MediaKeys.local(target.contentUri ?: target.recordUrl.ifBlank { target.url })

    override fun stableRemoteKey(target: PreparedPlaybackTarget, recordKey: String): String? = null

    override fun resolveExtensionSourceKind(target: PreparedPlaybackTarget): ExtensionSourceKind =
        if (!target.contentUri.isNullOrBlank()) ExtensionSourceKind.CONTENT_URI else ExtensionSourceKind.LOCAL

    override fun resolveLogicalPath(target: PreparedPlaybackTarget): String {
        val rawContentUri = target.contentUri?.takeIf { it.isNotBlank() }
        if (rawContentUri != null && rawContentUri.startsWith("content://", ignoreCase = true)) {
            val docSegment = rawContentUri.substringAfter("/document/", missingDelimiterValue = "")
                .ifEmpty { rawContentUri.substringAfter("/tree/", missingDelimiterValue = "") }
                .substringBefore('?')
                .substringBefore('#')
            if (docSegment.isNotEmpty()) {
                val decoded = decodeUrlComponentPreservingPlus(docSegment)
                val withoutVolume = if (':' in decoded) decoded.substringAfter(':') else decoded
                return withoutVolume.replace('\\', '/').replace(Regex("/+"), "/").trim('/')
            }
        }
        val rawPath = target.recordUrl.ifBlank { target.url }
        val normalized = when {
            rawPath.startsWith("file://", ignoreCase = true) -> {
                val uriRawPath = runCatching { URI(rawPath).rawPath }.getOrNull() ?: rawPath.removePrefix("file://")
                decodeUrlComponentPreservingPlus(uriRawPath)
            }
            rawPath.startsWith("/") -> rawPath
            else -> return ""
        }
        return LocalContentSiblingBridge.stripPrimaryStoragePrefix(normalized.replace('\\', '/'))
            .replace(Regex("/+"), "/")
            .trim('/')
    }

    override suspend fun validateRecentLaunch(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget {
        val canonicalUrl = request.url.ifBlank { request.contentUri.orEmpty() }
        check(canonicalUrl.isNotBlank()) {
            context.localizedStringOrFallback(
                R.string.player_err_local_invalid_url,
                "Invalid local playback URL",
            )
        }
        val playUrl = request.contentUri?.takeIf { it.isNotBlank() } ?: canonicalUrl
        withContext(Dispatchers.IO) {
            LocalMediaSourceSupport.verifyLocalMediaReadable(context, playUrl)
        }
        val resolvedProviderId = if (request.providerId == "CONTENT_URI") "CONTENT_URI" else providerId
        return PreparedPlaybackTarget(
            url = playUrl,
            recordUrl = canonicalUrl,
            headers = emptyMap(),
            httpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
            contentUri = request.contentUri,
            mediaKey = request.mediaKey,
            providerId = resolvedProviderId,
            sourceKind = MediaSourceKind.LOCAL,
            fileSizeBytes = request.fileSizeBytes,
            metadataBag = request.metadataBag,
        )
    }

    override suspend fun preparePlayback(
        context: Context,
        request: PlaybackPrepareRequest,
    ): PreparedPlaybackTarget {
        val playUrl = request.contentUri?.takeIf { it.isNotBlank() } ?: request.url
        withContext(Dispatchers.IO) {
            LocalMediaSourceSupport.verifyLocalMediaReadable(context, playUrl)
        }
        val resolvedProviderId = if (request.providerId == "CONTENT_URI") "CONTENT_URI" else providerId
        return PreparedPlaybackTarget(
            url = playUrl,
            recordUrl = request.url,
            headers = emptyMap(),
            httpRedirectPolicy = HttpRedirectPolicy.FOLLOW,
            contentUri = request.contentUri,
            mediaKey = request.mediaKey,
            providerId = resolvedProviderId,
            sourceKind = MediaSourceKind.LOCAL,
            fileSizeBytes = request.fileSizeBytes,
        )
    }

    override suspend fun streamMediaWindow(
        context: Context?,
        media: PlayableMedia,
        offset: Long,
        maxBytes: Long,
        onChunk: (buffer: ByteArray, length: Int) -> Unit,
    ): MediaWindowReadResult? = LocalMediaSourceSupport.streamMediaWindow(
        context = context,
        rawUriOrPath = media.contentUri ?: media.url,
        hintSize = media.fileSizeBytes,
        offset = offset,
        maxBytes = maxBytes,
        onChunk = onChunk,
    )

    override suspend fun loadSiblingSidecar(
        context: Context?,
        media: PlayableMedia,
        suffixes: List<String>,
        maxBytes: Long,
    ): SidecarFile? {
        val target = resolveLocalTarget(media.mediaKey, media.contentUri)
            ?: media.url.takeIf { it.isNotBlank() }
            ?: return null
        return LocalMediaSourceSupport.loadSiblingSidecar(
            context = context,
            target = target,
            videoTitle = media.title,
            suffixes = suffixes,
            maxBytes = maxBytes,
            enforceExternalFilePolicy = false,
        )
    }

    override suspend fun listSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
        videoTitle: String,
        preference: String,
    ): List<SiblingSubtitleCandidate> {
        val target = resolveLocalTarget(mediaKey, contentUri) ?: return emptyList()
        return LocalMediaSourceSupport.listSiblingSubtitles(context, target, videoTitle, preference)
    }

    override suspend fun listAllSiblingSubtitles(
        context: Context?,
        mediaKey: String?,
        contentUri: String?,
    ): List<SiblingSubtitleCandidate> {
        val target = resolveLocalTarget(mediaKey, contentUri) ?: return emptyList()
        return LocalMediaSourceSupport.listAllSiblingSubtitles(context, target)
    }

    override suspend fun buildSiblingQueue(
        context: Context,
        media: PlayableMedia,
    ): PlaybackQueue? = withContext(Dispatchers.IO) {
        val target = resolveLocalTarget(media.mediaKey, media.contentUri)
            ?: media.url.takeIf { it.isNotBlank() }
            ?: return@withContext null
        val isDirect = LocalMediaSourceSupport.isDirectFileUri(target)
        val rawEntries = if (isDirect) {
            LocalMediaSourceSupport.listDirectSiblingEntries(target)
        } else {
            // 单文件不可枚举的 SAF content:// 自动返回空列表并安全返回 null
            LocalMediaSourceSupport.listSafSiblingEntries(context.applicationContext, target)
        }.filter { !it.isDirectory && isVideoFile(it.name) }
        if (rawEntries.size <= 1) return@withContext null

        val settingsRepo = SettingsRepositoryProvider.get(context.applicationContext)
        settingsRepo.awaitLoaded()
        val sorted = WebDavFileSorter.sortInBackground(rawEntries, settingsRepo.state.value.browser.sortPreset)
        val currentIdx = sorted.indexOfFirst { entry ->
            if (isDirect) {
                val targetPath = if (target.startsWith("file://", ignoreCase = true)) {
                    runCatching { URI(target).path }.getOrNull() ?: target.toUri().path ?: target.removePrefix("file://")
                } else {
                    target
                }
                entry.path == targetPath
            } else {
                entry.path == target
            }
        }.let { idx ->
            if (idx >= 0) idx else sorted.indexOfFirst { it.name == media.title }
        }
        if (currentIdx !in sorted.indices) return@withContext null
        val items = sorted.map { entry ->
            PlayableMedia(
                url = entry.path,
                title = entry.name,
                sourceKind = MediaSourceKind.LOCAL,
                providerId = if (isDirect) providerId else "CONTENT_URI",
                contentUri = if (isDirect) null else entry.path,
                mediaKey = MediaKeys.local(entry.path),
                fileSizeBytes = entry.size.takeIf { it > 0L },
            )
        }
        PlaybackQueue(items = items, currentIndex = currentIdx)
    }

    private fun resolveLocalTarget(mediaKey: String?, contentUri: String?): String? {
        if (!contentUri.isNullOrBlank()) return contentUri
        if (mediaKey != null && mediaKey.startsWith("local:")) {
            return mediaKey.removePrefix("local:").takeIf { it.isNotBlank() }
        }
        return null
    }

    override suspend fun loadItems(context: Context): List<MediaSourceEntryItem> {
        val repo = repositoryProvider(context.applicationContext)
        return repo.loadAll().map { dir ->
            MediaSourceEntryItem(
                providerId = providerId,
                id = dir.uri,
                name = dir.name,
                subtitle = dir.uri,
                isDirectory = true,
            )
        }
    }

    override suspend fun removeItem(context: Context, itemId: String) {
        repositoryProvider(context.applicationContext).remove(itemId)
    }

    @Composable
    override fun AddChoiceFlow(
        choiceId: String,
        onItemsUpdated: () -> Unit,
        onDismiss: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val uiContext = LocalContext.current
        val context = uiContext.applicationContext
        val repo = remember(context) { repositoryProvider(context) }
        val scope = rememberCoroutineScope()
        val directReasonText = stringResource(R.string.player_source_local_direct_reason)
        val noDocumentsUiText = stringResource(R.string.player_source_local_no_documents_ui)
        var directPathReason by remember(choiceId) {
            mutableStateOf(
                if (choiceId == CHOICE_ADD_DIRECT) {
                    directReasonText
                } else {
                    null
                },
            )
        }
        var safLaunched by remember(choiceId) { mutableStateOf(false) }

        fun addUri(uri: String) {
            scope.launch {
                runSuspendCatching { repo.add(uri) }.fold(
                    onSuccess = {
                        onItemsUpdated()
                        onDismiss()
                    },
                    onFailure = {
                        onError(
                            uiContext.localizedStringOrFallback(
                                R.string.player_err_local_add_failed,
                                "Failed to add local folder",
                            ),
                        )
                        onDismiss()
                    },
                )
            }
        }

        val pickLocalTreeLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocumentTree(),
        ) { treeUri: Uri? ->
            if (treeUri != null) {
                addUri(treeUri.toString())
            } else if (directPathReason == null) {
                onDismiss()
            }
        }

        if (choiceId == CHOICE_ADD_SAF && !safLaunched && directPathReason == null) {
            LaunchedEffect(choiceId) {
                safLaunched = true
                safeLaunchDocumentTree(
                    launcher = pickLocalTreeLauncher,
                    onUnavailable = {
                        directPathReason = noDocumentsUiText
                    },
                )
            }
        }

        directPathReason?.let { reason ->
            DirectLocalPathDialog(
                reasonMessage = reason,
                onConfirmPath = { path ->
                    directPathReason = null
                    addUri(path)
                },
                onDismiss = {
                    directPathReason = null
                    onDismiss()
                },
                onSwitchToSaf = {
                    directPathReason = null
                    safeLaunchDocumentTree(
                        launcher = pickLocalTreeLauncher,
                        onUnavailable = {
                            directPathReason = noDocumentsUiText
                        },
                    )
                },
            )
        }
    }

    @Composable
    override fun BrowserContent(
        itemId: String,
        initialPath: String?,
        onPlay: (PlayableMedia) -> Unit,
        onExit: () -> Unit,
    ) {
        val context = LocalContext.current.applicationContext
        val repo = remember(context) { repositoryProvider(context) }
        val playbackRepo = remember(context) { PlaybackRecordRepositoryImpl.get(context) }
        LocalBrowserScreen(
            onPlay = onPlay,
            repository = repo,
            playbackRepository = playbackRepo,
            initialUri = itemId,
            initialPath = initialPath,
            onExit = onExit,
        )
    }

    companion object {
        const val CHOICE_ADD_SAF = "add_local_saf"
        const val CHOICE_ADD_DIRECT = "add_local_direct"
    }
}
