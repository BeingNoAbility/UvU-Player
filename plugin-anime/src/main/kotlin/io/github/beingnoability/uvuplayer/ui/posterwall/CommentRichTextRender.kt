package io.github.beingnoability.uvuplayer.ui.posterwall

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
import androidx.compose.foundation.text.appendInlineContent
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import io.github.beingnoability.uvuplayer.comment.contract.CommentImageLoader
import io.github.beingnoability.uvuplayer.comment.contract.CommentImageRenderConfig
import io.github.beingnoability.uvuplayer.comment.contract.CommentImageUrlDecision
import io.github.beingnoability.uvuplayer.comment.contract.CommentRichText
import io.github.beingnoability.uvuplayer.comment.contract.CommentRichTextNode
import io.github.beingnoability.uvuplayer.comment.contract.CommentTextStyle
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.plugin.AnimePlayerExtension
import io.github.beingnoability.uvuplayer.plugin.anime.R
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.ktor.http.Url
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface RichTextSegment {
    data class TextPart(val nodes: List<CommentRichTextNode>) : RichTextSegment
    data class ImagePart(val url: String) : RichTextSegment
}

internal fun splitRichTextSegments(nodes: List<CommentRichTextNode>): List<RichTextSegment> {
    val segments = mutableListOf<RichTextSegment>()
    val textBuffer = mutableListOf<CommentRichTextNode>()

    fun flushText() {
        if (textBuffer.isNotEmpty()) {
            segments += RichTextSegment.TextPart(textBuffer.toList())
            textBuffer.clear()
        }
    }

    nodes.forEach { node ->
        val image = node as? CommentRichTextNode.ImagePlaceholder
        if (image?.url != null) {
            flushText()
            segments += RichTextSegment.ImagePart(image.url!!)
        } else {
            textBuffer += node
        }
    }
    flushText()
    return segments
}

internal data class RichTextSegmentWithSlots(
    val segment: RichTextSegment,
    val emojiSlots: List<EmojiSlot>,
)

internal fun splitRichTextSegmentsWithSlots(
    nodes: List<CommentRichTextNode>,
    emojiBaseUrl: String,
    resolveEmojiPath: (String) -> String?,
): List<RichTextSegmentWithSlots> = splitRichTextSegments(nodes).mapIndexed { index, segment ->
    RichTextSegmentWithSlots(
        segment = segment,
        emojiSlots = when (segment) {
            is RichTextSegment.TextPart -> collectEmojiSlots(
                nodes = segment.nodes,
                emojiBaseUrl = emojiBaseUrl,
                resolveEmojiPath = resolveEmojiPath,
                idPrefix = "s$index-",
            )
            is RichTextSegment.ImagePart -> emptyList()
        },
    )
}

internal data class EmojiSlot(val contentId: String, val url: String, val code: String)

internal fun collectEmojiSlots(
    nodes: List<CommentRichTextNode>,
    emojiBaseUrl: String,
    resolveEmojiPath: (String) -> String?,
    idPrefix: String = "",
): List<EmojiSlot> {
    val base = emojiBaseUrl.trimEnd('/')
    if (base.isEmpty()) return emptyList()
    val slots = mutableListOf<EmojiSlot>()

    fun visit(list: List<CommentRichTextNode>) {
        list.forEach { node ->
            when (node) {
                is CommentRichTextNode.Styled -> visit(node.children)
                is CommentRichTextNode.Link -> visit(node.children)
                is CommentRichTextNode.Emoji -> {
                    val path = resolveEmojiPath(node.code)
                    if (path != null) {
                        slots += EmojiSlot(
                            contentId = "${idPrefix}emoji-${slots.size}",
                            url = "$base/$path",
                            code = node.code,
                        )
                    }
                }
                else -> Unit
            }
        }
    }
    visit(nodes)
    return slots
}

internal fun countValidEmojis(
    nodes: List<CommentRichTextNode>,
    resolveEmojiPath: (String) -> String?,
): Int {
    var count = 0
    fun visit(list: List<CommentRichTextNode>) {
        list.forEach { node ->
            when (node) {
                is CommentRichTextNode.Styled -> visit(node.children)
                is CommentRichTextNode.Link -> visit(node.children)
                is CommentRichTextNode.Emoji -> if (resolveEmojiPath(node.code) != null) count++
                else -> Unit
            }
        }
    }
    visit(nodes)
    return count
}

internal fun richTextPlainLength(nodes: List<CommentRichTextNode>): Int {
    var total = 0
    fun visit(list: List<CommentRichTextNode>) {
        list.forEach { node ->
            when (node) {
                is CommentRichTextNode.Text -> total += node.value.length
                is CommentRichTextNode.Styled -> visit(node.children)
                is CommentRichTextNode.Link -> visit(node.children)
                is CommentRichTextNode.Emoji, is CommentRichTextNode.ImagePlaceholder -> total += 1
            }
        }
    }
    visit(nodes)
    return total
}

internal fun containsSpoiler(nodes: List<CommentRichTextNode>): Boolean = nodes.any { node ->
    when (node) {
        is CommentRichTextNode.Styled ->
            node.style == CommentTextStyle.SPOILER || containsSpoiler(node.children)
        is CommentRichTextNode.Link -> containsSpoiler(node.children)
        else -> false
    }
}

internal fun truncatedRichTextNodes(
    nodes: List<CommentRichTextNode>,
    maxChars: Int,
): List<CommentRichTextNode> {
    require(maxChars >= 0) { "maxChars must not be negative" }
    if (richTextPlainLength(nodes) <= maxChars) return nodes

    var remaining = maxChars
    var stopped = false
    var midTextCut = false

    fun truncate(list: List<CommentRichTextNode>): List<CommentRichTextNode> {
        if (stopped) return emptyList()
        val out = mutableListOf<CommentRichTextNode>()
        for (node in list) {
            if (stopped) break
            when (node) {
                is CommentRichTextNode.Text -> {
                    if (remaining <= 0) {
                        stopped = true
                    } else if (node.value.length <= remaining) {
                        out += node
                        remaining -= node.value.length
                    } else {
                        out += node.copy(value = node.value.take(remaining) + "…")
                        remaining = 0
                        stopped = true
                        midTextCut = true
                    }
                }
                is CommentRichTextNode.Emoji,
                is CommentRichTextNode.ImagePlaceholder,
                -> {
                    if (remaining > 0) {
                        out += node
                        remaining -= 1
                    } else {
                        stopped = true
                    }
                }
                is CommentRichTextNode.Styled -> {
                    val children = truncate(node.children)
                    if (children.isNotEmpty()) out += node.copy(children = children)
                }
                is CommentRichTextNode.Link -> {
                    val children = truncate(node.children)
                    if (children.isNotEmpty()) out += node.copy(children = children)
                }
            }
        }
        return out
    }

    val result = truncate(nodes).toMutableList()
    if (stopped && !midTextCut && result.isNotEmpty()) {
        val last = result.last()
        if (last is CommentRichTextNode.Text) {
            result[result.lastIndex] = last.copy(value = last.value + "…")
        } else {
            result += CommentRichTextNode.Text("…")
        }
    }
    return result
}

internal fun parseSafeExternalHttpUrl(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.length > 2048) return null
    val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    if (uri.host.isNullOrBlank()) return null
    if (uri.rawUserInfo != null) return null
    return trimmed
}

internal data class RichTextLabels(
    val invalidImage: String = "[Invalid image]",
    val blockedImage: String = "[Image blocked]",
    val image: String = "[Image]",
    val remoteImage: String = "[Remote image, not auto-loaded]",
    val spoilerShowPill: String = "Tap to reveal spoiler",
    val spoilerShowStatic: String = "[Tap to reveal spoiler]",
    val spoilerHidePill: String = "[Hide spoiler]",
)

internal fun buildRichTextAnnotatedString(
    nodes: List<CommentRichTextNode>,
    revealSpoiler: Boolean,
    emojiSlots: List<EmojiSlot>,
    onSurfaceVariant: Color,
    surfaceVariant: Color,
    evaluateImagePolicy: (String) -> CommentImageUrlDecision = { CommentImageUrlDecision.CLICK_TO_LOAD },
    resolveEmojiPath: (String) -> String? = { null },
    primaryColor: Color = Color(0xFF42A5F5),
    isTv: Boolean = false,
    onOpenUrl: ((String) -> Unit)? = null,
    onToggleSpoiler: (() -> Unit)? = null,
    labels: RichTextLabels = RichTextLabels(),
): AnnotatedString = buildAnnotatedString {
    var emojiCursor = 0

    fun appendNodes(nodes: List<CommentRichTextNode>) {
        nodes.forEach { node ->
            when (node) {
                is CommentRichTextNode.Text -> append(node.value)
                is CommentRichTextNode.Emoji -> {
                    val slot = emojiSlots.getOrNull(emojiCursor)
                    if (slot != null && slot.code == node.code) {
                        appendInlineContent(slot.contentId, "(${node.code})")
                        emojiCursor++
                    } else {
                        append("(${node.code})")
                    }
                }
                is CommentRichTextNode.ImagePlaceholder -> append(
                    when (val imageUrl = node.url) {
                        null -> labels.invalidImage
                        else -> when (evaluateImagePolicy(imageUrl)) {
                            CommentImageUrlDecision.REJECT -> labels.blockedImage
                            CommentImageUrlDecision.AUTO_LOAD -> labels.image
                            CommentImageUrlDecision.CLICK_TO_LOAD -> labels.remoteImage
                        }
                    },
                )
                is CommentRichTextNode.Link -> {
                    val linkStyle = SpanStyle(color = Color(0xFF42A5F5), textDecoration = TextDecoration.Underline)
                    val safeUrl = if (!isTv && onOpenUrl != null && (revealSpoiler || !containsSpoiler(node.children))) {
                        parseSafeExternalHttpUrl(node.url)
                    } else null
                    if (safeUrl != null && onOpenUrl != null) {
                        withLink(
                            LinkAnnotation.Clickable(
                                tag = "url",
                                styles = TextLinkStyles(style = linkStyle),
                                linkInteractionListener = { onOpenUrl(safeUrl) },
                            ),
                        ) {
                            appendNodes(node.children)
                        }
                    } else {
                        withStyle(linkStyle) {
                            appendNodes(node.children)
                        }
                    }
                }
                is CommentRichTextNode.Styled -> {
                    if (node.style == CommentTextStyle.SPOILER && !revealSpoiler) {
                        val pillStyle = SpanStyle(
                            color = primaryColor,
                            background = surfaceVariant,
                            fontWeight = FontWeight.Medium,
                        )
                        if (!isTv && onToggleSpoiler != null) {
                            withLink(
                                LinkAnnotation.Clickable(
                                    tag = "spoiler",
                                    styles = TextLinkStyles(style = pillStyle),
                                    linkInteractionListener = { onToggleSpoiler() },
                                ),
                            ) {
                                append(" ${labels.spoilerShowPill} ")
                            }
                        } else {
                            withStyle(pillStyle) {
                                append(labels.spoilerShowStatic)
                            }
                        }
                        emojiCursor += countValidEmojis(node.children, resolveEmojiPath)
                    } else if (node.style == CommentTextStyle.SPOILER && !isTv && onToggleSpoiler != null) {
                        // 展开态正文不用外层 LinkAnnotation 包裹，避免压住内层 [url] 链接点击；末尾附独立可点 [收起剧透]
                        withStyle(SpanStyle(background = surfaceVariant)) {
                            appendNodes(node.children)
                        }
                        withLink(
                            LinkAnnotation.Clickable(
                                tag = "spoiler",
                                styles = TextLinkStyles(
                                    style = SpanStyle(
                                        color = primaryColor,
                                        background = surfaceVariant,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                ),
                                linkInteractionListener = { onToggleSpoiler() },
                            ),
                        ) {
                            append(" ${labels.spoilerHidePill} ")
                        }
                    } else {
                        val style = when (node.style) {
                            CommentTextStyle.BOLD -> SpanStyle(fontWeight = FontWeight.Bold)
                            CommentTextStyle.ITALIC -> SpanStyle(fontStyle = FontStyle.Italic)
                            CommentTextStyle.UNDERLINE -> SpanStyle(textDecoration = TextDecoration.Underline)
                            CommentTextStyle.STRIKE -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                            CommentTextStyle.QUOTE -> SpanStyle(color = onSurfaceVariant)
                            CommentTextStyle.COLOR -> node.value?.let(::safeTextColor)?.let { SpanStyle(color = it) } ?: SpanStyle()
                            CommentTextStyle.SIZE -> node.value?.toIntOrNull()?.takeIf { it in 8..48 }?.let { SpanStyle(fontSize = it.sp) } ?: SpanStyle()
                            CommentTextStyle.SPOILER -> SpanStyle(background = surfaceVariant)
                        }
                        if (node.style == CommentTextStyle.QUOTE) append("> ")
                        withStyle(style) { appendNodes(node.children) }
                    }
                }
            }
        }
    }
    appendNodes(nodes)
}

private fun safeTextColor(value: String): Color? = when (value.lowercase()) {
    "black" -> Color.Black
    "white" -> Color.White
    "red" -> Color.Red
    "green" -> Color.Green
    "blue" -> Color.Blue
    "gray" -> Color.Gray
    "yellow" -> Color.Yellow
    else -> value.takeIf {
        it.length in 7..9 && it.first() == '#' && it.drop(1).all { char -> char.isDigit() || char.lowercaseChar() in 'a'..'f' }
    }?.let { Color(it.removePrefix("#").toLong(16) or if (it.length == 7) 0xFF000000 else 0L) }
}

@Composable
internal fun CommentRichTextBlock(
    richText: CommentRichText,
    key: String,
    imageRenderConfig: CommentImageRenderConfig,
    imageLoader: CommentImageLoader,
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
    val segmented = remember(renderNodes, imageRenderConfig) {
        splitRichTextSegmentsWithSlots(
            nodes = renderNodes,
            emojiBaseUrl = imageRenderConfig.emojiBaseUrl,
            resolveEmojiPath = imageRenderConfig.resolveEmojiPath,
        )
    }
    val emojiSizeSp = if (isTv) 26.sp else 22.sp
    val inlineContentMap = remember(segmented, isTv, imageRenderConfig, imageLoader) {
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
                    allowedImageHosts = imageRenderConfig.allowedImageHosts,
                    allowCustomImageTls = imageRenderConfig.allowCustomImageTls,
                    imageLoader = imageLoader,
                    isTv = isTv,
                )
            }
        }
    }
    val richTextLabels = RichTextLabels(
        invalidImage = stringResource(R.string.anime_richtext_invalid_image),
        blockedImage = stringResource(R.string.anime_richtext_blocked_image),
        image = stringResource(R.string.anime_richtext_image),
        remoteImage = stringResource(R.string.anime_richtext_remote_image),
        spoilerShowPill = stringResource(R.string.anime_richtext_spoiler_show),
        spoilerShowStatic = stringResource(R.string.anime_richtext_spoiler_show_bracketed),
        spoilerHidePill = stringResource(R.string.anime_richtext_spoiler_hide),
    )
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        segmented.forEach { entry ->
            when (val segment = entry.segment) {
                is RichTextSegment.TextPart -> {
                    val text = remember(
                        segment,
                        entry.emojiSlots,
                        revealSpoiler,
                        onSurfaceVariant,
                        surfaceVariant,
                        primaryColor,
                        isTv,
                        richTextLabels,
                        imageRenderConfig,
                        imageLoader,
                    ) {
                        buildRichTextAnnotatedString(
                            nodes = segment.nodes,
                            revealSpoiler = revealSpoiler,
                            emojiSlots = entry.emojiSlots,
                            onSurfaceVariant = onSurfaceVariant,
                            surfaceVariant = surfaceVariant,
                            evaluateImagePolicy = { url ->
                                imageLoader.evaluateContentImagePolicy(url, imageRenderConfig.allowedImageHosts)
                            },
                            resolveEmojiPath = imageRenderConfig.resolveEmojiPath,
                            primaryColor = primaryColor,
                            isTv = isTv,
                            onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
                            onToggleSpoiler = { revealSpoiler = !revealSpoiler },
                            labels = richTextLabels,
                        )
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
                    allowedHosts = imageRenderConfig.allowedImageHosts,
                    allowCustomImageTls = imageRenderConfig.allowCustomImageTls,
                    imageLoader = imageLoader,
                    isTv = isTv,
                )
            }
        }
        if (collapsible) {
            TextButton(
                onClick = { expanded = !expanded },
                modifier = Modifier.tvFocusHighlight(),
            ) {
                Text(
                    if (expanded) stringResource(R.string.anime_collapse) else stringResource(R.string.anime_expand),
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
    allowedImageHosts: Set<String>,
    allowCustomImageTls: Boolean,
    imageLoader: CommentImageLoader,
    isTv: Boolean,
) {
    var state by remember(url, allowedImageHosts, allowCustomImageTls) { mutableStateOf<CommentImageUiState>(CommentImageUiState.Idle) }
    val scope = rememberCoroutineScope()
    fun load() {
        scope.launch {
            state = CommentImageUiState.Loading
            state = runSuspendCatching {
                imageLoader.loadContentImage(url, allowedImageHosts, allowCustomTls = allowCustomImageTls)
            }.fold(
                onSuccess = { CommentImageUiState.Loaded(it) },
                onFailure = { CommentImageUiState.Failed },
            )
        }
    }
    LaunchedEffect(url, allowedImageHosts, allowCustomImageTls) { load() }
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
            contentDescription = stringResource(R.string.anime_richtext_emoji_cd, code),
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
    allowedHosts: Set<String>,
    allowCustomImageTls: Boolean,
    imageLoader: CommentImageLoader,
    isTv: Boolean = false,
) {
    val policy = remember(url, allowedHosts, imageLoader) {
        imageLoader.evaluateContentImagePolicy(url, allowedHosts)
    }
    var state by remember(url, allowedHosts, allowCustomImageTls) { mutableStateOf<CommentImageUiState>(CommentImageUiState.Idle) }
    var previewVisible by remember(url) { mutableStateOf(false) }
    var previewAspectRatio by remember(url) { mutableStateOf<Float?>(null) }
    val scope = rememberCoroutineScope()

    fun load() {
        scope.launch {
            state = CommentImageUiState.Loading
            state = runSuspendCatching {
                imageLoader.loadContentImage(url, allowedHosts, allowCustomTls = allowCustomImageTls)
            }.fold(
                onSuccess = { CommentImageUiState.Loaded(it) },
                onFailure = { CommentImageUiState.Failed },
            )
        }
    }

    LaunchedEffect(url, allowedHosts, policy, allowCustomImageTls) {
        if (policy == CommentImageUrlDecision.AUTO_LOAD ||
            imageLoader.shouldRestoreContentImage(url, allowedHosts, allowCustomImageTls)
        ) {
            load()
        }
    }

    when (val current = state) {
        is CommentImageUiState.Loaded -> LoadedContentImage(
            bytes = current.bytes,
            url = url,
            allowedHosts = allowedHosts,
            allowCustomImageTls = allowCustomImageTls,
            imageLoader = imageLoader,
            onDecodeError = { state = CommentImageUiState.Failed },
            onClickPreview = { ratio ->
                previewAspectRatio = ratio
                previewVisible = true
            },
        )
        is CommentImageUiState.Loading -> ContentImageLoadingBox()
        is CommentImageUiState.Failed -> ContentImageBox(
            stringResource(R.string.anime_richtext_image_load_failed),
            filled = false,
        ) { load() }
        is CommentImageUiState.Idle -> when (policy) {
            CommentImageUrlDecision.REJECT -> ContentImageBox(
                stringResource(R.string.anime_richtext_blocked_image),
                filled = false,
                onClick = null,
            )
            CommentImageUrlDecision.AUTO_LOAD -> ContentImageLoadingBox()
            CommentImageUrlDecision.CLICK_TO_LOAD -> ContentImageBox(
                stringResource(R.string.anime_richtext_image_click_to_load, contentImageHostLabel(url)),
                filled = true,
            ) { load() }
        }
    }

    if (previewVisible) {
        (state as? CommentImageUiState.Loaded)?.let { loaded ->
            CommentImagePreviewDialog(
                bytes = loaded.bytes,
                fileStem = commentContentImageFileStem(url),
                previewAspectRatio = previewAspectRatio,
                isTv = isTv,
                onDismiss = { previewVisible = false },
            )
        }
    }
}

internal fun resolvePreviewBoxHeightDp(
    windowHeightDp: Dp,
    intrinsicRatio: Float?,
): Dp {
    val maxHeight = (windowHeightDp * 0.55f).coerceIn(200.dp, 420.dp)
    val minHeight = 180.dp.coerceAtMost(maxHeight)
    val validRatio = intrinsicRatio?.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.5f, 3f)
        ?: return maxHeight.coerceAtMost(280.dp).coerceAtLeast(minHeight)
    return (320.dp / validRatio).coerceIn(minHeight, maxHeight)
}

@Composable
private fun CommentImagePreviewDialog(
    bytes: ByteArray,
    fileStem: String,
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
        title = { Text(stringResource(R.string.anime_image_preview_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier.fillMaxWidth().height(previewBoxHeight),
                    contentAlignment = Alignment.Center,
                ) {
                    AsyncImage(
                        model = model,
                        contentDescription = stringResource(R.string.anime_image_preview_cd),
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
                                        AnimePlayerExtension.publishImage("$fileStem.$ext", mimeType) {
                                            bytes.inputStream()
                                        }
                                    }
                                }
                                saveStatus = result.fold(
                                    onSuccess = {
                                        context.localizedStringOrFallback(
                                            R.string.anime_image_save_success,
                                            "Saved: $it",
                                            it,
                                        )
                                    },
                                    onFailure = {
                                        val unknown = context.localizedStringOrFallback(
                                            R.string.anime_error_unknown,
                                            "Unknown error",
                                        )
                                        val reason = it.message ?: unknown
                                        context.localizedStringOrFallback(
                                            R.string.anime_image_save_failed,
                                            "Save failed: $reason",
                                            reason,
                                        )
                                    },
                                )
                                saving = false
                            }
                        },
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Text(
                            if (saving) {
                                stringResource(R.string.anime_image_saving)
                            } else {
                                stringResource(R.string.anime_image_save_to_gallery)
                            },
                        )
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.anime_close))
                }
            }
        },
    )
}

@Composable
private fun LoadedContentImage(
    bytes: ByteArray,
    url: String,
    allowedHosts: Set<String>,
    allowCustomImageTls: Boolean,
    imageLoader: CommentImageLoader,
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
            imageLoader.invalidateContentImage(url, allowedHosts, allowCustomImageTls)
            onDecodeError()
        }
    }
    val intrinsicSize = painter.intrinsicSize
    if (painterState is AsyncImagePainter.State.Error) {
        ContentImageBox(
            stringResource(R.string.anime_richtext_image_decode_failed),
            filled = false,
            onClick = onDecodeError,
        )
    } else if (intrinsicSize.width > 0f && intrinsicSize.height > 0f) {
        val ratio = (intrinsicSize.width / intrinsicSize.height).coerceIn(0.5f, 3f)
        Image(
            painter = painter,
            contentDescription = stringResource(R.string.anime_richtext_comment_image_cd),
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
            .then(
                if (filled) Modifier.background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
                else Modifier,
            )
            .then(if (onClick != null) Modifier.tvFocusHighlight().clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun contentImageHostLabel(url: String): String {
    val host = runCatching { Url(url).host }.getOrNull()?.takeIf { it.isNotBlank() }
    return host ?: url.take(40)
}

internal fun commentContentImageFileStem(url: String): String {
    val base = runCatching { Url(url).segments }.getOrNull()
        ?.lastOrNull()?.takeIf { it.isNotBlank() } ?: return "Comment_Image"
    val stem = base.substringBeforeLast('.', base)
    return if (stem.isBlank() || stem.all { it == '.' }) "Comment_Image" else stem
}

/** 按文件魔数识别图片扩展名与 MIME 类型（JPEG / PNG / GIF / WebP），未知格式回退 PNG。 */
internal fun detectImageFormat(bytes: ByteArray): Pair<String, String> = when {
    bytes.size >= 3 &&
        bytes[0] == 0xFF.toByte() &&
        bytes[1] == 0xD8.toByte() &&
        bytes[2] == 0xFF.toByte() -> "jpg" to "image/jpeg"
    bytes.size >= 8 &&
        bytes[0] == 0x89.toByte() &&
        bytes[1] == 0x50.toByte() &&
        bytes[2] == 0x4E.toByte() &&
        bytes[3] == 0x47.toByte() &&
        bytes[4] == 0x0D.toByte() &&
        bytes[5] == 0x0A.toByte() &&
        bytes[6] == 0x1A.toByte() &&
        bytes[7] == 0x0A.toByte() -> "png" to "image/png"
    bytes.size >= 6 &&
        bytes[0] == 'G'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == '8'.code.toByte() &&
        (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
        bytes[5] == 'a'.code.toByte() -> "gif" to "image/gif"
    bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() &&
        bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() &&
        bytes[11] == 'P'.code.toByte() -> "webp" to "image/webp"
    else -> "png" to "image/png"
}
