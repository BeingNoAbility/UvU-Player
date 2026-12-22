package io.github.beingnoability.uvuplayer.ui.posterwall

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import io.github.beingnoability.uvuplayer.bangumi.BangumiImageUrlPolicy
import io.github.beingnoability.uvuplayer.bangumi.OFFICIAL_BANGUMI_ENDPOINTS
import io.github.beingnoability.uvuplayer.bangumi.bangumiContentImageUrlPolicy
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiImagePools
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiRichText
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiRichTextNode
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiTextStyle
import io.github.beingnoability.uvuplayer.bangumi.comment.bangumiEmojiImagePath
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.publishAndroidImage
import io.github.beingnoability.uvuplayer.ui.theme.rememberWindowContainerHeightDp
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import io.ktor.http.Url
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface RichTextSegment {
    data class TextPart(val nodes: List<BangumiRichTextNode>) : RichTextSegment
    data class ImagePart(val url: String) : RichTextSegment
}

internal fun splitRichTextSegments(nodes: List<BangumiRichTextNode>): List<RichTextSegment> {
    val segments = mutableListOf<RichTextSegment>()
    val textBuffer = mutableListOf<BangumiRichTextNode>()

    fun flushText() {
        if (textBuffer.isNotEmpty()) {
            segments += RichTextSegment.TextPart(textBuffer.toList())
            textBuffer.clear()
        }
    }

    nodes.forEach { node ->
        val image = node as? BangumiRichTextNode.ImagePlaceholder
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
    nodes: List<BangumiRichTextNode>,
    emojiBaseUrl: String,
): List<RichTextSegmentWithSlots> = splitRichTextSegments(nodes).mapIndexed { index, segment ->
    RichTextSegmentWithSlots(
        segment = segment,
        emojiSlots = when (segment) {
            is RichTextSegment.TextPart -> collectEmojiSlots(segment.nodes, emojiBaseUrl, idPrefix = "s$index-")
            is RichTextSegment.ImagePart -> emptyList()
        },
    )
}

internal data class EmojiSlot(val contentId: String, val url: String, val code: String)

internal fun collectEmojiSlots(
    nodes: List<BangumiRichTextNode>,
    emojiBaseUrl: String,
    idPrefix: String = "",
): List<EmojiSlot> {
    val base = emojiBaseUrl.trimEnd('/')
    val slots = mutableListOf<EmojiSlot>()

    fun visit(list: List<BangumiRichTextNode>) {
        list.forEach { node ->
            when (node) {
                is BangumiRichTextNode.Styled -> visit(node.children)
                is BangumiRichTextNode.Link -> visit(node.children)
                is BangumiRichTextNode.Emoji -> {
                    val path = bangumiEmojiImagePath(node.code)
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

internal fun countValidEmojis(nodes: List<BangumiRichTextNode>): Int {
    var count = 0
    fun visit(list: List<BangumiRichTextNode>) {
        list.forEach { node ->
            when (node) {
                is BangumiRichTextNode.Styled -> visit(node.children)
                is BangumiRichTextNode.Link -> visit(node.children)
                is BangumiRichTextNode.Emoji -> if (bangumiEmojiImagePath(node.code) != null) count++
                else -> Unit
            }
        }
    }
    visit(nodes)
    return count
}

internal fun richTextPlainLength(nodes: List<BangumiRichTextNode>): Int {
    var total = 0
    fun visit(list: List<BangumiRichTextNode>) {
        list.forEach { node ->
            when (node) {
                is BangumiRichTextNode.Text -> total += node.value.length
                is BangumiRichTextNode.Styled -> visit(node.children)
                is BangumiRichTextNode.Link -> visit(node.children)
                is BangumiRichTextNode.Emoji, is BangumiRichTextNode.ImagePlaceholder -> total += 1
            }
        }
    }
    visit(nodes)
    return total
}

internal fun containsSpoiler(nodes: List<BangumiRichTextNode>): Boolean = nodes.any { node ->
    when (node) {
        is BangumiRichTextNode.Styled ->
            node.style == BangumiTextStyle.SPOILER || containsSpoiler(node.children)
        is BangumiRichTextNode.Link -> containsSpoiler(node.children)
        else -> false
    }
}

internal fun truncatedRichTextNodes(
    nodes: List<BangumiRichTextNode>,
    maxChars: Int,
): List<BangumiRichTextNode> {
    require(maxChars >= 0) { "maxChars 不能为负" }
    if (richTextPlainLength(nodes) <= maxChars) return nodes

    var remaining = maxChars
    var stopped = false
    var midTextCut = false

    fun truncate(list: List<BangumiRichTextNode>): List<BangumiRichTextNode> {
        if (stopped) return emptyList()
        val out = mutableListOf<BangumiRichTextNode>()
        for (node in list) {
            if (stopped) break
            when (node) {
                is BangumiRichTextNode.Text -> {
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
                is BangumiRichTextNode.Emoji,
                is BangumiRichTextNode.ImagePlaceholder,
                -> {
                    if (remaining > 0) {
                        out += node
                        remaining -= 1
                    } else {
                        stopped = true
                    }
                }
                is BangumiRichTextNode.Styled -> {
                    val children = truncate(node.children)
                    if (children.isNotEmpty()) out += node.copy(children = children)
                }
                is BangumiRichTextNode.Link -> {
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
        if (last is BangumiRichTextNode.Text) {
            result[result.lastIndex] = last.copy(value = last.value + "…")
        } else {
            result += BangumiRichTextNode.Text("…")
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

internal fun buildRichTextAnnotatedString(
    nodes: List<BangumiRichTextNode>,
    revealSpoiler: Boolean,
    emojiSlots: List<EmojiSlot>,
    onSurfaceVariant: Color,
    surfaceVariant: Color,
    allowedImageHosts: Set<String> = OFFICIAL_BANGUMI_ENDPOINTS.allowedAvatarHosts,
    primaryColor: Color = Color(0xFF42A5F5),
    isTv: Boolean = false,
    onOpenUrl: ((String) -> Unit)? = null,
    onToggleSpoiler: (() -> Unit)? = null,
): AnnotatedString = buildAnnotatedString {
    var emojiCursor = 0

    fun appendNodes(nodes: List<BangumiRichTextNode>) {
        nodes.forEach { node ->
            when (node) {
                is BangumiRichTextNode.Text -> append(node.value)
                is BangumiRichTextNode.Emoji -> {
                    val slot = emojiSlots.getOrNull(emojiCursor)
                    if (slot != null && slot.code == node.code) {
                        appendInlineContent(slot.contentId, "(${node.code})")
                        emojiCursor++
                    } else {
                        append("(${node.code})")
                    }
                }
                is BangumiRichTextNode.ImagePlaceholder -> append(
                    when (val imageUrl = node.url) {
                        null -> "[无效图片]"
                        else -> when (bangumiContentImageUrlPolicy(imageUrl, allowedImageHosts)) {
                            BangumiImageUrlPolicy.REJECT -> "[图片已拦截]"
                            BangumiImageUrlPolicy.AUTO_LOAD -> "[图片]"
                            BangumiImageUrlPolicy.CLICK_TO_LOAD -> "[远程图片，未自动加载]"
                        }
                    },
                )
                is BangumiRichTextNode.Link -> {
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
                is BangumiRichTextNode.Styled -> {
                    if (node.style == BangumiTextStyle.SPOILER && !revealSpoiler) {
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
                                append(" 点击显示剧透 ")
                            }
                        } else {
                            withStyle(pillStyle) {
                                append("[点击显示剧透]")
                            }
                        }
                        emojiCursor += countValidEmojis(node.children)
                    } else if (node.style == BangumiTextStyle.SPOILER && !isTv && onToggleSpoiler != null) {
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
                            append(" [收起剧透] ")
                        }
                    } else {
                        val style = when (node.style) {
                            BangumiTextStyle.BOLD -> SpanStyle(fontWeight = FontWeight.Bold)
                            BangumiTextStyle.ITALIC -> SpanStyle(fontStyle = FontStyle.Italic)
                            BangumiTextStyle.UNDERLINE -> SpanStyle(textDecoration = TextDecoration.Underline)
                            BangumiTextStyle.STRIKE -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                            BangumiTextStyle.QUOTE -> SpanStyle(color = onSurfaceVariant)
                            BangumiTextStyle.COLOR -> node.value?.let(::safeTextColor)?.let { SpanStyle(color = it) } ?: SpanStyle()
                            BangumiTextStyle.SIZE -> node.value?.toIntOrNull()?.takeIf { it in 8..48 }?.let { SpanStyle(fontSize = it.sp) } ?: SpanStyle()
                            BangumiTextStyle.SPOILER -> SpanStyle(background = surfaceVariant)
                        }
                        if (node.style == BangumiTextStyle.QUOTE) append("> ")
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
internal fun BangumiRichTextText(
    richText: BangumiRichText,
    key: String,
    small: Boolean = false,
    isTv: Boolean = false,
    emojiBaseUrl: String = OFFICIAL_BANGUMI_ENDPOINTS.imageBaseUrl,
    allowedImageHosts: Set<String> = OFFICIAL_BANGUMI_ENDPOINTS.allowedAvatarHosts,
    allowCustomImageTls: Boolean = false,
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
    val segmented = remember(renderNodes, emojiBaseUrl) { splitRichTextSegmentsWithSlots(renderNodes, emojiBaseUrl) }
    val emojiSizeSp = if (isTv) 26.sp else 22.sp
    val inlineContentMap = remember(segmented, isTv) {
        segmented.flatMap { it.emojiSlots }.associate { slot ->
            slot.contentId to InlineTextContent(
                placeholder = Placeholder(
                    width = emojiSizeSp,
                    height = emojiSizeSp,
                    placeholderVerticalAlign = PlaceholderVerticalAlign.Center,
                ),
            ) {
                BangumiEmojiImage(slot.url, slot.code, allowedImageHosts, isTv = isTv, allowCustomImageTls = allowCustomImageTls)
            }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        segmented.forEach { entry ->
            when (val segment = entry.segment) {
                is RichTextSegment.TextPart -> {
                    val text = remember(segment, entry.emojiSlots, revealSpoiler, onSurfaceVariant, surfaceVariant, primaryColor, isTv) {
                        buildRichTextAnnotatedString(
                            nodes = segment.nodes,
                            revealSpoiler = revealSpoiler,
                            emojiSlots = entry.emojiSlots,
                            onSurfaceVariant = onSurfaceVariant,
                            surfaceVariant = surfaceVariant,
                            allowedImageHosts = allowedImageHosts,
                            primaryColor = primaryColor,
                            isTv = isTv,
                            onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
                            onToggleSpoiler = { revealSpoiler = !revealSpoiler },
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
                        // 手机端通过 LinkAnnotation 统一分流 [url] 与 [mask] 零冲突；TV 保持整段切剧透不跳外链
                        modifier = if (isTv && renderHasSpoiler) {
                            Modifier.tvFocusHighlight().clickable { revealSpoiler = !revealSpoiler }
                        } else Modifier,
                        inlineContent = inlineContentMap,
                    )
                }
                is RichTextSegment.ImagePart -> BangumiContentImageBlock(
                    url = segment.url,
                    allowedHosts = allowedImageHosts,
                    allowCustomImageTls = allowCustomImageTls,
                    isTv = isTv,
                )
            }
        }
        if (collapsible) {
            TextButton(
                onClick = { expanded = !expanded },
                modifier = Modifier.tvFocusHighlight(),
            ) {
                Text(if (expanded) "收起" else "展开", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun BangumiEmojiImage(
    url: String,
    code: String,
    allowedImageHosts: Set<String>,
    isTv: Boolean,
    allowCustomImageTls: Boolean = false,
) {
    var state by remember(url, allowedImageHosts, allowCustomImageTls) { mutableStateOf<BangumiImageUiState>(BangumiImageUiState.Idle) }
    val scope = rememberCoroutineScope()
    fun load() {
        scope.launch {
            state = BangumiImageUiState.Loading
            state = runSuspendCatching {
                BangumiImagePools.content.load(url, allowedImageHosts, allowCustomTls = allowCustomImageTls)
            }.fold(
                onSuccess = { BangumiImageUiState.Loaded(it) },
                onFailure = { BangumiImageUiState.Failed },
            )
        }
    }
    LaunchedEffect(url, allowedImageHosts, allowCustomImageTls) { load() }
    val platformContext = LocalPlatformContext.current
    val bytes = (state as? BangumiImageUiState.Loaded)?.bytes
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
            contentDescription = "表情 $code",
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(boxSize),
        )
    } else if (state is BangumiImageUiState.Failed) {
        Text(
            "($code)",
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            // 仅手机端允许点击失败内嵌表情重试，杜绝 TV 端产生微型 26dp 焦点陷阱
            modifier = Modifier.size(boxSize).then(if (!isTv) Modifier.clickable(onClick = ::load) else Modifier),
        )
    } else {
        Text("($code)", style = MaterialTheme.typography.bodySmall, maxLines = 1)
    }
}

private sealed interface BangumiImageUiState {
    data object Idle : BangumiImageUiState
    data object Loading : BangumiImageUiState
    data class Loaded(val bytes: ByteArray) : BangumiImageUiState
    data object Failed : BangumiImageUiState
}

@Composable
internal fun BangumiContentImageBlock(
    url: String,
    allowedHosts: Set<String>,
    allowCustomImageTls: Boolean = false,
    isTv: Boolean = false,
) {
    val policy = remember(url, allowedHosts) { bangumiContentImageUrlPolicy(url, allowedHosts) }
    var state by remember(url, allowedHosts, allowCustomImageTls) { mutableStateOf<BangumiImageUiState>(BangumiImageUiState.Idle) }
    var previewVisible by remember(url) { mutableStateOf(false) }
    var previewAspectRatio by remember(url) { mutableStateOf<Float?>(null) }
    val scope = rememberCoroutineScope()

    fun load() {
        scope.launch {
            state = BangumiImageUiState.Loading
            state = runSuspendCatching {
                BangumiImagePools.content.load(url, allowedHosts, allowCustomTls = allowCustomImageTls)
            }.fold(
                onSuccess = { BangumiImageUiState.Loaded(it) },
                onFailure = { BangumiImageUiState.Failed },
            )
        }
    }

    LaunchedEffect(url, allowedHosts, policy, allowCustomImageTls) {
        if (policy == BangumiImageUrlPolicy.AUTO_LOAD || BangumiImagePools.content.shouldRestore(url, allowedHosts, allowCustomImageTls)) {
            load()
        }
    }

    when (val current = state) {
        is BangumiImageUiState.Loaded -> LoadedContentImage(
            bytes = current.bytes,
            url = url,
            allowedHosts = allowedHosts,
            allowCustomImageTls = allowCustomImageTls,
            onDecodeError = { state = BangumiImageUiState.Failed },
            onClickPreview = { ratio ->
                previewAspectRatio = ratio
                previewVisible = true
            },
        )
        is BangumiImageUiState.Loading -> ContentImageLoadingBox()
        is BangumiImageUiState.Failed -> ContentImageBox("图片加载失败，点击重试", filled = false) { load() }
        is BangumiImageUiState.Idle -> when (policy) {
            BangumiImageUrlPolicy.REJECT -> ContentImageBox("[图片已拦截]", filled = false, onClick = null)
            BangumiImageUrlPolicy.AUTO_LOAD -> ContentImageLoadingBox()
            BangumiImageUrlPolicy.CLICK_TO_LOAD -> ContentImageBox(
                "点击加载外部图片 · ${contentImageHostLabel(url)}",
                filled = true,
            ) { load() }
        }
    }

    if (previewVisible) {
        (state as? BangumiImageUiState.Loaded)?.let { loaded ->
            BangumiImagePreviewDialog(
                bytes = loaded.bytes,
                fileStem = bangumiContentImageFileStem(url),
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
private fun BangumiImagePreviewDialog(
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
        title = { Text("评论图片预览") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier.fillMaxWidth().height(previewBoxHeight),
                    contentAlignment = Alignment.Center,
                ) {
                    AsyncImage(
                        model = model,
                        contentDescription = "评论图片大图",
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
                                        publishAndroidImage(context, "$fileStem.$ext", mimeType) {
                                            bytes.inputStream()
                                        }
                                    }
                                }
                                saveStatus = result.fold(
                                    onSuccess = { "已保存：$it" },
                                    onFailure = { "保存失败：${it.message ?: "未知错误"}" },
                                )
                                saving = false
                            }
                        },
                        modifier = Modifier.tvFocusHighlight(),
                    ) {
                        Text(if (saving) "保存中…" else "保存到相册")
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                    Text("关闭")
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
    allowCustomImageTls: Boolean = false,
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
            BangumiImagePools.content.invalidate(url, allowedHosts, allowCustomImageTls)
            onDecodeError()
        }
    }
    val intrinsicSize = painter.intrinsicSize
    if (painterState is AsyncImagePainter.State.Error) {
        ContentImageBox("图片解码失败，点击重试", filled = false, onClick = onDecodeError)
    } else if (intrinsicSize.width > 0f && intrinsicSize.height > 0f) {
        val ratio = (intrinsicSize.width / intrinsicSize.height).coerceIn(0.5f, 3f)
        Image(
            painter = painter,
            contentDescription = "评论图片",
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

internal fun bangumiContentImageFileStem(url: String): String {
    val base = runCatching { Url(url).segments }.getOrNull()
        ?.lastOrNull()?.takeIf { it.isNotBlank() } ?: return "Bangumi_Comment_Image"
    val stem = base.substringBeforeLast('.', base)
    return if (stem.isBlank() || stem.all { it == '.' }) "Bangumi_Comment_Image" else stem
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
