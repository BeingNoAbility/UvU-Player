package io.github.beingnoability.uvuplayer.ext.comment.android.ui

import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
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
import io.github.beingnoability.uvuplayer.ext.comment.CommentImageUrlDecision
import io.github.beingnoability.uvuplayer.ext.comment.CommentRichTextNode
import io.github.beingnoability.uvuplayer.ext.comment.CommentTextStyle
import io.ktor.http.Url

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
        val imageUrl = (node as? CommentRichTextNode.ImagePlaceholder)?.url
        if (imageUrl != null) {
            flushText()
            segments += RichTextSegment.ImagePart(imageUrl)
        } else {
            textBuffer += node
        }
    }
    flushText()
    return segments
}

internal data class EmojiSlot(val contentId: String, val url: String, val code: String)

internal data class RichTextSegmentWithSlots(
    val segment: RichTextSegment,
    val emojiSlots: List<EmojiSlot>,
)

internal fun splitRichTextSegmentsWithSlots(
    nodes: List<CommentRichTextNode>,
): List<RichTextSegmentWithSlots> = splitRichTextSegments(nodes).mapIndexed { index, segment ->
    RichTextSegmentWithSlots(
        segment = segment,
        emojiSlots = when (segment) {
            is RichTextSegment.TextPart -> collectEmojiSlots(segment.nodes, idPrefix = "s$index-")
            is RichTextSegment.ImagePart -> emptyList()
        },
    )
}

internal fun collectEmojiSlots(
    nodes: List<CommentRichTextNode>,
    idPrefix: String = "",
): List<EmojiSlot> {
    val slots = mutableListOf<EmojiSlot>()
    fun visit(list: List<CommentRichTextNode>) {
        list.forEach { node ->
            when (node) {
                is CommentRichTextNode.Styled -> visit(node.children)
                is CommentRichTextNode.Link -> visit(node.children)
                is CommentRichTextNode.Emoji -> {
                    val imgUrl = node.imageUrl?.takeIf { it.isNotBlank() }
                    if (imgUrl != null) {
                        slots += EmojiSlot(contentId = "${idPrefix}emoji-${slots.size}", url = imgUrl, code = node.code)
                    }
                }
                else -> Unit
            }
        }
    }
    visit(nodes)
    return slots
}

internal fun countImageEmojis(nodes: List<CommentRichTextNode>): Int {
    var count = 0
    fun visit(list: List<CommentRichTextNode>) {
        list.forEach { node ->
            when (node) {
                is CommentRichTextNode.Styled -> visit(node.children)
                is CommentRichTextNode.Link -> visit(node.children)
                is CommentRichTextNode.Emoji -> if (!node.imageUrl.isNullOrBlank()) count++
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
    val remoteImage: String = "[Remote image]",
    val spoilerShowPill: String = "Tap to reveal spoiler",
    val spoilerShowStatic: String = "[Tap to reveal spoiler]",
    val spoilerHidePill: String = "[Hide spoiler]",
)

internal data class RichTextStyleConfig(
    val onSurfaceVariant: Color,
    val surfaceVariant: Color,
    val primaryColor: Color = Color(0xFF1A5CC8),
    val isTv: Boolean = false,
    val evaluateImagePolicy: (String) -> CommentImageUrlDecision = { CommentImageUrlDecision.CLICK_TO_LOAD },
    val onOpenUrl: ((String) -> Unit)? = null,
    val onToggleSpoiler: (() -> Unit)? = null,
    val labels: RichTextLabels = RichTextLabels(),
)

internal fun buildRichTextAnnotatedString(
    nodes: List<CommentRichTextNode>,
    revealSpoiler: Boolean,
    emojiSlots: List<EmojiSlot>,
    style: RichTextStyleConfig,
): AnnotatedString = buildAnnotatedString {
    var emojiCursor = 0

    fun appendNodes(list: List<CommentRichTextNode>) {
        list.forEach { node ->
            when (node) {
                is CommentRichTextNode.Text -> append(node.value)
                is CommentRichTextNode.Emoji -> {
                    val slot = emojiSlots.getOrNull(emojiCursor)
                    val unicode = node.unicode?.takeIf { it.isNotBlank() }
                    if (!node.imageUrl.isNullOrBlank() && slot != null && slot.code == node.code) {
                        appendInlineContent(slot.contentId, node.unicode ?: "(${node.code})")
                        emojiCursor++
                    } else if (unicode != null) {
                        append(unicode)
                    } else {
                        append("(${node.code})")
                    }
                }
                is CommentRichTextNode.ImagePlaceholder -> append(
                    when (val imageUrl = node.url) {
                        null -> style.labels.invalidImage
                        else -> when (style.evaluateImagePolicy(imageUrl)) {
                            CommentImageUrlDecision.REJECT -> style.labels.blockedImage
                            CommentImageUrlDecision.AUTO_LOAD -> style.labels.image
                            CommentImageUrlDecision.CLICK_TO_LOAD -> style.labels.remoteImage
                        }
                    },
                )
                is CommentRichTextNode.Link -> appendLinkNode(node, revealSpoiler, style, ::appendNodes)
                is CommentRichTextNode.Styled -> {
                    val skipped = appendStyledNode(node, revealSpoiler, style, ::appendNodes)
                    emojiCursor += skipped
                }
            }
        }
    }
    appendNodes(nodes)
}

private fun AnnotatedString.Builder.appendLinkNode(
    node: CommentRichTextNode.Link,
    revealSpoiler: Boolean,
    style: RichTextStyleConfig,
    appendChildren: (List<CommentRichTextNode>) -> Unit,
) {
    val linkStyle = SpanStyle(color = style.primaryColor, textDecoration = TextDecoration.Underline)
    val onOpenUrl = style.onOpenUrl
    val safeUrl = if (!style.isTv && onOpenUrl != null && (revealSpoiler || !containsSpoiler(node.children))) {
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
            appendChildren(node.children)
        }
    } else {
        withStyle(linkStyle) { appendChildren(node.children) }
    }
}

private fun AnnotatedString.Builder.appendStyledNode(
    node: CommentRichTextNode.Styled,
    revealSpoiler: Boolean,
    style: RichTextStyleConfig,
    appendChildren: (List<CommentRichTextNode>) -> Unit,
): Int {
    val onToggle = style.onToggleSpoiler
    if (node.style == CommentTextStyle.SPOILER && !revealSpoiler) {
        val pillStyle = SpanStyle(color = style.primaryColor, background = style.surfaceVariant, fontWeight = FontWeight.Medium)
        if (!style.isTv && onToggle != null) {
            withLink(
                LinkAnnotation.Clickable(
                    tag = "spoiler",
                    styles = TextLinkStyles(style = pillStyle),
                    linkInteractionListener = { onToggle() },
                ),
            ) {
                append(" ${style.labels.spoilerShowPill} ")
            }
        } else {
            withStyle(pillStyle) { append(style.labels.spoilerShowStatic) }
        }
        return countImageEmojis(node.children)
    }
    if (node.style == CommentTextStyle.SPOILER && !style.isTv && onToggle != null) {
        withStyle(SpanStyle(background = style.surfaceVariant)) { appendChildren(node.children) }
        withLink(
            LinkAnnotation.Clickable(
                tag = "spoiler",
                styles = TextLinkStyles(
                    style = SpanStyle(color = style.primaryColor, background = style.surfaceVariant, fontWeight = FontWeight.Medium),
                ),
                linkInteractionListener = { onToggle() },
            ),
        ) {
            append(" ${style.labels.spoilerHidePill} ")
        }
        return 0
    }
    val spanStyle = when (node.style) {
        CommentTextStyle.BOLD -> SpanStyle(fontWeight = FontWeight.Bold)
        CommentTextStyle.ITALIC -> SpanStyle(fontStyle = FontStyle.Italic)
        CommentTextStyle.UNDERLINE -> SpanStyle(textDecoration = TextDecoration.Underline)
        CommentTextStyle.STRIKE -> SpanStyle(textDecoration = TextDecoration.LineThrough)
        CommentTextStyle.QUOTE -> SpanStyle(color = style.onSurfaceVariant)
        CommentTextStyle.COLOR -> node.value?.let(::safeTextColor)?.let { SpanStyle(color = it) } ?: SpanStyle()
        CommentTextStyle.SIZE -> node.value?.toIntOrNull()?.takeIf { it in 8..48 }?.let { SpanStyle(fontSize = it.sp) } ?: SpanStyle()
        CommentTextStyle.SPOILER -> SpanStyle(background = style.surfaceVariant)
    }
    if (node.style == CommentTextStyle.QUOTE) append("> ")
    withStyle(spanStyle) { appendChildren(node.children) }
    return 0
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

internal fun resolvePreviewBoxHeightDp(windowHeightDp: Dp, intrinsicRatio: Float?): Dp {
    val maxHeight = (windowHeightDp * 0.55f).coerceIn(200.dp, 420.dp)
    val minHeight = 180.dp.coerceAtMost(maxHeight)
    val validRatio = intrinsicRatio?.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.5f, 3f)
        ?: return maxHeight.coerceAtMost(280.dp).coerceAtLeast(minHeight)
    return (320.dp / validRatio).coerceIn(minHeight, maxHeight)
}

internal fun contentImageHostLabel(url: String): String =
    runCatching { Url(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: url.take(40)

internal fun commentContentImageFileStem(url: String): String {
    val base = runCatching { Url(url).segments }.getOrNull()?.lastOrNull()?.takeIf { it.isNotBlank() } ?: return "Comment_Image"
    val stem = base.substringBeforeLast('.', base)
    return if (stem.isBlank() || stem.all { it == '.' }) "Comment_Image" else stem
}

internal fun detectImageFormat(bytes: ByteArray): Pair<String, String> = when {
    bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> "jpg" to "image/jpeg"
    bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() &&
        bytes[3] == 0x47.toByte() && bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
        bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte() -> "png" to "image/png"
    bytes.size >= 6 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() &&
        bytes[3] == '8'.code.toByte() && (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
        bytes[5] == 'a'.code.toByte() -> "gif" to "image/gif"
    bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() && bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte() -> "webp" to "image/webp"
    else -> "png" to "image/png"
}
