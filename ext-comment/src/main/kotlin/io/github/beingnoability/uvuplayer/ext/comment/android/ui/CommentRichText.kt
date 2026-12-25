package io.github.beingnoability.uvuplayer.ext.comment.android.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ext.comment.CommentImageUrlDecision
import io.github.beingnoability.uvuplayer.ext.comment.CommentMediaPolicy
import io.github.beingnoability.uvuplayer.ext.comment.CommentRichText
import io.github.beingnoability.uvuplayer.ext.comment.android.R
import io.github.beingnoability.uvuplayer.ext.comment.android.SafeCommentImagePipeline
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

@Composable
internal fun CommentRichTextBlock(
    richText: CommentRichText,
    key: String,
    sourceId: String,
    mediaPolicy: CommentMediaPolicy,
    imagePipeline: SafeCommentImagePipeline,
    publishImage: suspend (displayName: String, mimeType: String, openInput: () -> InputStream) -> String,
    small: Boolean = false,
    isTv: Boolean = false,
    maxCollapsedChars: Int = 200,
) {
    var revealSpoiler by remember(key) { mutableStateOf(false) }
    val plainLength = remember(richText) { richTextPlainLength(richText.nodes) }
    val collapsible = plainLength > maxCollapsedChars
    var expanded by remember(key) { mutableStateOf(false) }
    val renderNodes = remember(richText, collapsible, expanded, maxCollapsedChars) {
        if (collapsible && !expanded) truncatedRichTextNodes(richText.nodes, maxCollapsedChars) else richText.nodes
    }
    val renderHasSpoiler = remember(renderNodes) { containsSpoiler(renderNodes) }
    val onSurface = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val surfaceVariant = MaterialTheme.colorScheme.surfaceVariant
    val primaryColor = MaterialTheme.colorScheme.primary
    val uriHandler = LocalUriHandler.current
    val segmented = remember(renderNodes) { splitRichTextSegmentsWithSlots(renderNodes) }
    val emojiSizeSp = if (isTv) 26.sp else 22.sp
    val inlineContentMap = remember(segmented, isTv, sourceId, mediaPolicy, imagePipeline) {
        segmented.flatMap { it.emojiSlots }.associate { slot ->
            slot.contentId to InlineTextContent(
                placeholder = Placeholder(
                    width = emojiSizeSp,
                    height = emojiSizeSp,
                    placeholderVerticalAlign = PlaceholderVerticalAlign.Center,
                ),
            ) {
                CommentEmojiImage(
                    url = slot.url,
                    code = slot.code,
                    sourceId = sourceId,
                    mediaPolicy = mediaPolicy,
                    imagePipeline = imagePipeline,
                    isTv = isTv,
                )
            }
        }
    }
    val richTextLabels = RichTextLabels(
        invalidImage = stringResource(R.string.cm_rt_invalid_image),
        blockedImage = stringResource(R.string.cm_rt_blocked_image),
        image = stringResource(R.string.cm_rt_image),
        remoteImage = stringResource(R.string.cm_rt_remote_image),
        spoilerShowPill = stringResource(R.string.cm_rt_spoiler_show),
        spoilerShowStatic = stringResource(R.string.cm_rt_spoiler_show_bracketed),
        spoilerHidePill = stringResource(R.string.cm_rt_spoiler_hide),
    )
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        segmented.forEach { entry ->
            when (val segment = entry.segment) {
                is RichTextSegment.TextPart -> {
                    val styleConfig = RichTextStyleConfig(
                        onSurfaceVariant = onSurfaceVariant,
                        surfaceVariant = surfaceVariant,
                        primaryColor = primaryColor,
                        isTv = isTv,
                        evaluateImagePolicy = { url -> imagePipeline.evaluateContentImagePolicy(url, mediaPolicy) },
                        onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
                        onToggleSpoiler = { revealSpoiler = !revealSpoiler },
                        labels = richTextLabels,
                    )
                    val text = remember(
                        segment,
                        entry.emojiSlots,
                        revealSpoiler,
                        onSurfaceVariant,
                        surfaceVariant,
                        primaryColor,
                        isTv,
                        richTextLabels,
                        mediaPolicy,
                        imagePipeline,
                    ) {
                        buildRichTextAnnotatedString(segment.nodes, revealSpoiler, entry.emojiSlots, styleConfig)
                    }
                    val textStyle = when {
                        isTv && !small -> MaterialTheme.typography.bodyLarge
                        isTv -> MaterialTheme.typography.bodyMedium
                        small -> MaterialTheme.typography.bodySmall
                        else -> MaterialTheme.typography.bodyMedium
                    }
                    Text(
                        text = text,
                        style = textStyle,
                        color = onSurface,
                        modifier = if (isTv && renderHasSpoiler) {
                            Modifier.tvFocusHighlight().clickable { revealSpoiler = !revealSpoiler }
                        } else Modifier,
                        inlineContent = inlineContentMap,
                    )
                }
                is RichTextSegment.ImagePart -> CommentContentImageBlock(
                    url = segment.url,
                    sourceId = sourceId,
                    mediaPolicy = mediaPolicy,
                    imagePipeline = imagePipeline,
                    publishImage = publishImage,
                    isTv = isTv,
                )
            }
        }
        if (collapsible) {
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.tvFocusHighlight()) {
                Text(
                    if (expanded) stringResource(R.string.cm_collapse) else stringResource(R.string.cm_expand),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

@Composable
private fun CommentEmojiImage(
    url: String,
    code: String,
    sourceId: String,
    mediaPolicy: CommentMediaPolicy,
    imagePipeline: SafeCommentImagePipeline,
    isTv: Boolean,
) {
    var state by remember(url, sourceId, mediaPolicy) { mutableStateOf<CommentImageUiState>(CommentImageUiState.Idle) }
    val scope = rememberCoroutineScope()
    fun load() {
        scope.launch {
            state = CommentImageUiState.Loading
            state = runSuspendCatching {
                imagePipeline.loadContentImage(sourceId, url, mediaPolicy)
            }.fold(
                onSuccess = { CommentImageUiState.Loaded(it) },
                onFailure = { CommentImageUiState.Failed },
            )
        }
    }
    LaunchedEffect(url, sourceId, mediaPolicy) { load() }
    val platformContext = LocalPlatformContext.current
    val bytes = (state as? CommentImageUiState.Loaded)?.bytes
    val imageRequest = remember(bytes, platformContext) {
        bytes?.let {
            ImageRequest.Builder(platformContext)
                .data(it)
                .size(128, 128)
                .diskCachePolicy(CachePolicy.DISABLED)
                .build()
        }
    }
    val boxSize = if (isTv) 26.dp else 22.dp
    if (imageRequest != null) {
        AsyncImage(
            model = imageRequest,
            contentDescription = stringResource(R.string.cm_rt_emoji_cd, code),
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(boxSize),
        )
    } else if (state is CommentImageUiState.Failed) {
        Text(
            "($code)",
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            modifier = Modifier.size(boxSize).then(if (!isTv) Modifier.clickable(onClick = ::load) else Modifier),
        )
    } else {
        Text("($code)", style = MaterialTheme.typography.bodySmall, maxLines = 1)
    }
}

private sealed interface CommentImageUiState {
    data object Idle : CommentImageUiState
    data object Loading : CommentImageUiState
    data class Loaded(val bytes: ByteArray) : CommentImageUiState
    data object Failed : CommentImageUiState
}

@Composable
internal fun CommentContentImageBlock(
    url: String,
    sourceId: String,
    mediaPolicy: CommentMediaPolicy,
    imagePipeline: SafeCommentImagePipeline,
    publishImage: suspend (displayName: String, mimeType: String, openInput: () -> InputStream) -> String,
    isTv: Boolean = false,
) {
    val decision = remember(url, mediaPolicy, imagePipeline) {
        imagePipeline.evaluateContentImagePolicy(url, mediaPolicy)
    }
    var state by remember(url, sourceId, mediaPolicy) { mutableStateOf<CommentImageUiState>(CommentImageUiState.Idle) }
    var previewVisible by remember(url) { mutableStateOf(false) }
    var previewAspectRatio by remember(url) { mutableStateOf<Float?>(null) }
    val scope = rememberCoroutineScope()

    fun load() {
        scope.launch {
            state = CommentImageUiState.Loading
            state = runSuspendCatching {
                imagePipeline.loadContentImage(sourceId, url, mediaPolicy)
            }.fold(
                onSuccess = { CommentImageUiState.Loaded(it) },
                onFailure = { CommentImageUiState.Failed },
            )
        }
    }

    LaunchedEffect(url, sourceId, decision, mediaPolicy) {
        if (decision == CommentImageUrlDecision.AUTO_LOAD ||
            imagePipeline.shouldRestoreContentImage(sourceId, url, mediaPolicy)
        ) {
            load()
        }
    }

    when (val current = state) {
        is CommentImageUiState.Loaded -> LoadedContentImage(
            bytes = current.bytes,
            url = url,
            sourceId = sourceId,
            mediaPolicy = mediaPolicy,
            imagePipeline = imagePipeline,
            onDecodeError = { state = CommentImageUiState.Failed },
            onClickPreview = { ratio ->
                previewAspectRatio = ratio
                previewVisible = true
            },
        )
        is CommentImageUiState.Loading -> ContentImageLoadingBox()
        is CommentImageUiState.Failed -> ContentImageBox(stringResource(R.string.cm_rt_image_failed), filled = false) { load() }
        is CommentImageUiState.Idle -> when (decision) {
            CommentImageUrlDecision.REJECT -> ContentImageBox(stringResource(R.string.cm_rt_blocked_image), filled = false, onClick = null)
            CommentImageUrlDecision.AUTO_LOAD -> ContentImageLoadingBox()
            CommentImageUrlDecision.CLICK_TO_LOAD -> ContentImageBox(
                stringResource(R.string.cm_rt_image_click, contentImageHostLabel(url)),
                filled = true,
            ) { load() }
        }
    }

    if (previewVisible) {
        (state as? CommentImageUiState.Loaded)?.let { loaded ->
            CommentImagePreviewDialog(
                bytes = loaded.bytes,
                fileStem = commentContentImageFileStem(url),
                publishImage = publishImage,
                previewAspectRatio = previewAspectRatio,
                isTv = isTv,
                onDismiss = { previewVisible = false },
            )
        }
    }
}

@Composable
private fun CommentImagePreviewDialog(
    bytes: ByteArray,
    fileStem: String,
    publishImage: suspend (displayName: String, mimeType: String, openInput: () -> InputStream) -> String,
    previewAspectRatio: Float? = null,
    isTv: Boolean = false,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val platformContext = LocalPlatformContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var saveStatus by remember { mutableStateOf<String?>(null) }

    val model = remember(bytes, platformContext) {
        ImageRequest.Builder(platformContext)
            .data(bytes)
            .size(1280, 1280)
            .diskCachePolicy(CachePolicy.DISABLED)
            .build()
    }

    val windowHeightDp = rememberWindowContainerHeightDp()
    val previewBoxHeight = resolvePreviewBoxHeightDp(windowHeightDp, previewAspectRatio)
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).widthIn(max = 560.dp),
        title = { Text(stringResource(R.string.cm_preview_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(modifier = Modifier.fillMaxWidth().height(previewBoxHeight), contentAlignment = Alignment.Center) {
                    AsyncImage(
                        model = model,
                        contentDescription = stringResource(R.string.cm_preview_cd),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                saveStatus?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!isTv) {
                    TextButton(
                        enabled = !saving,
                        onClick = {
                            saving = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runSuspendCatching {
                                        val (ext, mimeType) = detectImageFormat(bytes)
                                        publishImage("$fileStem.$ext", mimeType) { bytes.inputStream() }
                                    }
                                }
                                saveStatus = result.fold(
                                    onSuccess = { context.localizedStringOrFallback(R.string.cm_save_success, "Saved: $it", it) },
                                    onFailure = {
                                        val unknown = context.localizedStringOrFallback(R.string.cm_unknown_error, "Unknown error")
                                        val reason = it.message ?: unknown
                                        context.localizedStringOrFallback(R.string.cm_save_failed, "Save failed: $reason", reason)
                                    },
                                )
                                saving = false
                            }
                        },
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Text(if (saving) stringResource(R.string.cm_saving) else stringResource(R.string.cm_save_to_gallery))
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.cm_close))
                }
            }
        },
    )
}

@Composable
private fun LoadedContentImage(
    bytes: ByteArray,
    url: String,
    sourceId: String,
    mediaPolicy: CommentMediaPolicy,
    imagePipeline: SafeCommentImagePipeline,
    onDecodeError: () -> Unit,
    onClickPreview: (Float?) -> Unit,
) {
    val platformContext = LocalPlatformContext.current
    val painter = rememberAsyncImagePainter(
        ImageRequest.Builder(platformContext)
            .data(bytes)
            .size(640, 640)
            .diskCachePolicy(CachePolicy.DISABLED)
            .build(),
    )
    val painterState by painter.state.collectAsState()
    LaunchedEffect(painterState) {
        if (painterState is AsyncImagePainter.State.Error) {
            imagePipeline.invalidateContentImage(sourceId, url, mediaPolicy)
            onDecodeError()
        }
    }
    val intrinsicSize = painter.intrinsicSize
    if (painterState is AsyncImagePainter.State.Error) {
        ContentImageBox(stringResource(R.string.cm_rt_image_decode_failed), filled = false, onClick = onDecodeError)
    } else if (intrinsicSize.width > 0f && intrinsicSize.height > 0f) {
        val ratio = (intrinsicSize.width / intrinsicSize.height).coerceIn(0.5f, 3f)
        Image(
            painter = painter,
            contentDescription = stringResource(R.string.cm_rt_image_cd),
            contentScale = ContentScale.FillWidth,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(ratio)
                .clipToBounds()
                .tvFocusHighlight()
                .clickable { onClickPreview(ratio) },
        )
    } else {
        Box(Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(16.dp))
        }
    }
}

@Composable
private fun ContentImageLoadingBox() {
    Box(Modifier.fillMaxWidth().height(48.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(16.dp))
    }
}

@Composable
private fun ContentImageBox(label: String, filled: Boolean, onClick: (() -> Unit)?) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .then(if (filled) Modifier.background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)) else Modifier)
            .then(if (onClick != null) Modifier.tvFocusHighlight().clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
