package io.github.beingnoability.uvuplayer.ext.comment.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beingnoability.uvuplayer.ext.comment.CommentImageUrlDecision
import io.github.beingnoability.uvuplayer.ext.comment.CommentRichText
import io.github.beingnoability.uvuplayer.ext.comment.CommentRichTextNode
import io.github.beingnoability.uvuplayer.ext.comment.CommentTextStyle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommentRichTextLogicTest {

    private val defaultStyle = RichTextStyleConfig(
        onSurfaceVariant = Color(0xFF999999),
        surfaceVariant = Color(0xFF222222),
        primaryColor = Color(0xFF42A5F5),
    )

    @Test
    fun `splitRichTextSegments splits interleaved text and valid images while keeping null image placeholders inline`() {
        assertEquals(emptyList(), splitRichTextSegments(emptyList()))

        val nodes = listOf(
            CommentRichTextNode.Text("Before "),
            CommentRichTextNode.ImagePlaceholder(null),
            CommentRichTextNode.ImagePlaceholder("https://cdn.example.com/1.png"),
            CommentRichTextNode.Text("Middle"),
            CommentRichTextNode.ImagePlaceholder("https://cdn.example.com/2.jpg"),
            CommentRichTextNode.ImagePlaceholder("https://cdn.example.com/3.webp"),
            CommentRichTextNode.Text("After"),
        )
        val segments = splitRichTextSegments(nodes)
        assertEquals(6, segments.size)

        val seg0 = assertIs<RichTextSegment.TextPart>(segments[0])
        assertEquals(2, seg0.nodes.size)
        assertEquals(CommentRichTextNode.ImagePlaceholder(null), seg0.nodes[1])

        assertEquals(RichTextSegment.ImagePart("https://cdn.example.com/1.png"), segments[1])
        assertEquals(RichTextSegment.TextPart(listOf(CommentRichTextNode.Text("Middle"))), segments[2])
        assertEquals(RichTextSegment.ImagePart("https://cdn.example.com/2.jpg"), segments[3])
        assertEquals(RichTextSegment.ImagePart("https://cdn.example.com/3.webp"), segments[4])
        assertEquals(RichTextSegment.TextPart(listOf(CommentRichTextNode.Text("After"))), segments[5])
    }

    @Test
    fun `splitRichTextSegmentsWithSlots scopes emoji content IDs per segment and leaves image parts empty`() {
        val nodes = listOf(
            CommentRichTextNode.Emoji(code = "bgm01", imageUrl = "https://img.example.com/e1.png"),
            CommentRichTextNode.Emoji(code = "bgm02", imageUrl = "https://img.example.com/e2.png"),
            CommentRichTextNode.ImagePlaceholder("https://img.example.com/photo.png"),
            CommentRichTextNode.Emoji(code = "bgm01", imageUrl = "https://img.example.com/e1.png"),
        )
        val withSlots = splitRichTextSegmentsWithSlots(nodes)
        assertEquals(3, withSlots.size)
        assertEquals(listOf("s0-emoji-0", "s0-emoji-1"), withSlots[0].emojiSlots.map { it.contentId })
        assertEquals(emptyList(), withSlots[1].emojiSlots)
        assertEquals(listOf("s2-emoji-0"), withSlots[2].emojiSlots.map { it.contentId })
        val allIds = withSlots.flatMap { it.emojiSlots }.map { it.contentId }
        assertEquals(allIds.size, allIds.toSet().size)
    }

    @Test
    fun `collectEmojiSlots traverses nested quotes spoilers and links filters blank urls and gives unique content IDs`() {
        val nodes = listOf(
            CommentRichTextNode.Emoji(code = "no_url", imageUrl = null, unicode = "😀"),
            CommentRichTextNode.Emoji(code = "blank_url", imageUrl = "   ", unicode = "😉"),
            CommentRichTextNode.Styled(
                style = CommentTextStyle.QUOTE,
                children = listOf(
                    CommentRichTextNode.Styled(
                        style = CommentTextStyle.SPOILER,
                        children = listOf(
                            CommentRichTextNode.Emoji(code = "bgm38", imageUrl = "https://img.example.com/38.png"),
                        ),
                    ),
                ),
            ),
            CommentRichTextNode.Link(
                url = "https://example.com",
                children = listOf(
                    CommentRichTextNode.Emoji(code = "bgm38", imageUrl = "https://img.example.com/38.png"),
                    CommentRichTextNode.Emoji(code = "bgm24", imageUrl = "https://img.example.com/24.png"),
                ),
            ),
        )
        val slots = collectEmojiSlots(nodes, idPrefix = "p-")
        assertEquals(3, slots.size)
        assertEquals(
            listOf(
                EmojiSlot("p-emoji-0", "https://img.example.com/38.png", "bgm38"),
                EmojiSlot("p-emoji-1", "https://img.example.com/38.png", "bgm38"),
                EmojiSlot("p-emoji-2", "https://img.example.com/24.png", "bgm24"),
            ),
            slots,
        )
        assertEquals(3, slots.map { it.contentId }.toSet().size)
    }

    @Test
    fun `countImageEmojis counts only non-blank image emojis across nested trees`() {
        val nodes = listOf(
            CommentRichTextNode.Text("hi"),
            CommentRichTextNode.ImagePlaceholder("https://img.example.com/pic.png"),
            CommentRichTextNode.Emoji("plain", imageUrl = null, unicode = "👍"),
            CommentRichTextNode.Emoji("blank", imageUrl = ""),
            CommentRichTextNode.Styled(
                CommentTextStyle.BOLD,
                listOf(CommentRichTextNode.Emoji("e1", imageUrl = "https://img.example.com/1.png")),
            ),
            CommentRichTextNode.Link(
                "https://example.com",
                listOf(CommentRichTextNode.Emoji("e2", imageUrl = "https://img.example.com/2.png")),
            ),
        )
        assertEquals(2, countImageEmojis(nodes))
        assertEquals(0, countImageEmojis(emptyList()))
    }

    @Test
    fun `richTextPlainLength sums text lengths recursively and counts emojis and images as one`() {
        val nodes = listOf(
            CommentRichTextNode.Text("Hello"),
            CommentRichTextNode.Styled(
                CommentTextStyle.QUOTE,
                listOf(
                    CommentRichTextNode.Link(
                        "https://example.com",
                        listOf(CommentRichTextNode.Text("World")),
                    ),
                ),
            ),
            CommentRichTextNode.Emoji("e1", imageUrl = "https://img.example.com/1.png"),
            CommentRichTextNode.ImagePlaceholder("https://img.example.com/p.png"),
            CommentRichTextNode.ImagePlaceholder(null),
        )
        assertEquals(13, richTextPlainLength(nodes))
        assertEquals(0, richTextPlainLength(emptyList()))
    }

    @Test
    fun `containsSpoiler detects top-level and deeply nested spoilers across styled and link nodes`() {
        val noSpoiler = listOf(
            CommentRichTextNode.Text("Safe"),
            CommentRichTextNode.Styled(CommentTextStyle.BOLD, listOf(CommentRichTextNode.Text("Bold"))),
            CommentRichTextNode.Link("https://example.com", listOf(CommentRichTextNode.Text("Link"))),
        )
        assertFalse(containsSpoiler(noSpoiler))
        assertFalse(CommentRichText(noSpoiler).hasSpoiler)

        val directSpoiler = listOf(
            CommentRichTextNode.Styled(CommentTextStyle.SPOILER, listOf(CommentRichTextNode.Text("Secret"))),
        )
        assertTrue(containsSpoiler(directSpoiler))
        assertTrue(CommentRichText(directSpoiler).hasSpoiler)

        val nestedInQuoteAndLink = listOf(
            CommentRichTextNode.Styled(
                CommentTextStyle.QUOTE,
                listOf(
                    CommentRichTextNode.Link(
                        "https://example.com",
                        listOf(
                            CommentRichTextNode.Styled(
                                CommentTextStyle.SPOILER,
                                listOf(CommentRichTextNode.Text("Hidden")),
                            ),
                        ),
                    ),
                ),
            ),
        )
        assertTrue(containsSpoiler(nestedInQuoteAndLink))
        assertTrue(CommentRichText(nestedInQuoteAndLink).hasSpoiler)
    }

    @Test
    fun `truncatedRichTextNodes rejects negative maxChars and preserves original nodes when within limit`() {
        assertFailsWith<IllegalArgumentException> {
            truncatedRichTextNodes(listOf(CommentRichTextNode.Text("abc")), -1)
        }
        val nodes = listOf(
            CommentRichTextNode.Text("abc"),
            CommentRichTextNode.Emoji("e1", unicode = "😀"),
        )
        assertEquals(nodes, truncatedRichTextNodes(nodes, 4))
        assertEquals(nodes, truncatedRichTextNodes(nodes, 10))
        assertEquals(emptyList(), truncatedRichTextNodes(nodes, 0))
    }

    @Test
    fun `truncatedRichTextNodes cuts mid-text cleanly and preserves nested styled and link wrappers`() {
        val nodes = listOf(
            CommentRichTextNode.Text("Hi "),
            CommentRichTextNode.Styled(
                CommentTextStyle.BOLD,
                listOf(
                    CommentRichTextNode.Link(
                        "https://example.com",
                        listOf(CommentRichTextNode.Text("abcdef")),
                    ),
                ),
            ),
            CommentRichTextNode.Styled(
                CommentTextStyle.ITALIC,
                listOf(CommentRichTextNode.Text("dropped")),
            ),
        )
        val truncated = truncatedRichTextNodes(nodes, 6)
        assertEquals(
            listOf(
                CommentRichTextNode.Text("Hi "),
                CommentRichTextNode.Styled(
                    CommentTextStyle.BOLD,
                    listOf(
                        CommentRichTextNode.Link(
                            "https://example.com",
                            listOf(CommentRichTextNode.Text("abc…")),
                        ),
                    ),
                ),
            ),
            truncated,
        )
    }

    @Test
    fun `truncatedRichTextNodes appends ellipsis cleanly at exact node boundaries without corrupting atomic nodes`() {
        val textBoundary = listOf(
            CommentRichTextNode.Text("abc"),
            CommentRichTextNode.Text("def"),
        )
        assertEquals(
            listOf(CommentRichTextNode.Text("abc…")),
            truncatedRichTextNodes(textBoundary, 3),
        )

        val emoji = CommentRichTextNode.Emoji("bgm01", imageUrl = "https://img.example.com/1.png")
        val emojiBoundary = listOf(
            emoji,
            CommentRichTextNode.Text("later"),
        )
        assertEquals(
            listOf(emoji, CommentRichTextNode.Text("…")),
            truncatedRichTextNodes(emojiBoundary, 1),
        )

        val image = CommentRichTextNode.ImagePlaceholder("https://img.example.com/p.png")
        val imageBoundary = listOf(
            image,
            CommentRichTextNode.Text("caption"),
        )
        assertEquals(
            listOf(image, CommentRichTextNode.Text("…")),
            truncatedRichTextNodes(imageBoundary, 1),
        )
    }

    @Test
    fun `parseSafeExternalHttpUrl accepts http and https and strictly rejects unsafe or malformed urls`() {
        assertEquals("http://example.com/a?b=1#c", parseSafeExternalHttpUrl("  http://example.com/a?b=1#c  "))
        assertEquals("https://bgm.tv/ep/12345", parseSafeExternalHttpUrl("https://bgm.tv/ep/12345"))
        assertEquals("HTTPS://EXAMPLE.ORG/path", parseSafeExternalHttpUrl("HTTPS://EXAMPLE.ORG/path"))

        val exactLimitUrl = "https://example.com/" + "a".repeat(2048 - "https://example.com/".length)
        assertEquals(2048, exactLimitUrl.length)
        assertEquals(exactLimitUrl, parseSafeExternalHttpUrl(exactLimitUrl))
        assertNull(parseSafeExternalHttpUrl(exactLimitUrl + "x"))

        val rejected = listOf(
            "",
            "   ",
            "javascript:alert(1)",
            "JAVASCRIPT:void(0)",
            "file:///etc/passwd",
            "data:text/html,<script>alert(1)</script>",
            "content://media/external/images/1",
            "ftp://example.com/file.zip",
            "intent://scan/#Intent;end",
            "tel:+1234567890",
            "https:///missing-host",
            "http://",
            "https://user:pass@example.com/secret",
            "https://example.com/bad space",
            "https://[invalid-host",
            "not-a-url",
        )
        for (url in rejected) {
            assertNull(parseSafeExternalHttpUrl(url), "must reject url='$url'")
        }
    }

    @Test
    fun `buildRichTextAnnotatedString applies BBCode styles quote prefix color and size bounds`() {
        val nodes = listOf(
            CommentRichTextNode.Styled(CommentTextStyle.BOLD, listOf(CommentRichTextNode.Text("B"))),
            CommentRichTextNode.Styled(CommentTextStyle.ITALIC, listOf(CommentRichTextNode.Text("I"))),
            CommentRichTextNode.Styled(CommentTextStyle.UNDERLINE, listOf(CommentRichTextNode.Text("U"))),
            CommentRichTextNode.Styled(CommentTextStyle.STRIKE, listOf(CommentRichTextNode.Text("S"))),
            CommentRichTextNode.Styled(CommentTextStyle.QUOTE, listOf(CommentRichTextNode.Text("Q"))),
            CommentRichTextNode.Styled(CommentTextStyle.COLOR, listOf(CommentRichTextNode.Text("R")), value = "red"),
            CommentRichTextNode.Styled(CommentTextStyle.COLOR, listOf(CommentRichTextNode.Text("H")), value = "#112233"),
            CommentRichTextNode.Styled(CommentTextStyle.COLOR, listOf(CommentRichTextNode.Text("A")), value = "#80112233"),
            CommentRichTextNode.Styled(CommentTextStyle.COLOR, listOf(CommentRichTextNode.Text("X")), value = "invalid"),
            CommentRichTextNode.Styled(CommentTextStyle.SIZE, listOf(CommentRichTextNode.Text("Z")), value = "18"),
            CommentRichTextNode.Styled(CommentTextStyle.SIZE, listOf(CommentRichTextNode.Text("O")), value = "99"),
        )
        val result = buildRichTextAnnotatedString(nodes, revealSpoiler = false, emojiSlots = emptyList(), style = defaultStyle)
        assertEquals("BIUS> QRHAXZO", result.text)

        val styles = result.spanStyles
        assertTrue(styles.any { it.item.fontWeight == FontWeight.Bold })
        assertTrue(styles.any { it.item.fontStyle == FontStyle.Italic })
        assertTrue(styles.any { it.item.textDecoration == TextDecoration.Underline })
        assertTrue(styles.any { it.item.textDecoration == TextDecoration.LineThrough })
        assertTrue(styles.any { it.item.color == defaultStyle.onSurfaceVariant })
        assertTrue(styles.any { it.item.color == Color.Red })
        assertTrue(styles.any { it.item.color == Color(0xFF112233) })
        assertTrue(styles.any { it.item.color == Color(0x80112233) })
        assertTrue(styles.any { it.item.fontSize == 18.sp })
        assertFalse(styles.any { it.item.fontSize == 99.sp })
    }

    @Test
    fun `buildRichTextAnnotatedString handles collapsed and expanded spoilers while preserving emoji cursor alignment`() {
        val spoilerWithTrailingEmoji = listOf(
            CommentRichTextNode.Styled(
                CommentTextStyle.SPOILER,
                listOf(
                    CommentRichTextNode.Text("Secret "),
                    CommentRichTextNode.Emoji("hidden_e", imageUrl = "https://img.example.com/h.png"),
                ),
            ),
            CommentRichTextNode.Text(" after "),
            CommentRichTextNode.Emoji("visible_e", imageUrl = "https://img.example.com/v.png"),
        )
        val slots = collectEmojiSlots(spoilerWithTrailingEmoji, idPrefix = "s0-")
        var toggleCalls = 0
        val interactiveStyle = defaultStyle.copy(onToggleSpoiler = { toggleCalls++ })

        // Collapsed interactive mode skips hidden spoiler image emojis so trailing emoji still aligns with its slot
        val collapsed = buildRichTextAnnotatedString(
            spoilerWithTrailingEmoji,
            revealSpoiler = false,
            emojiSlots = slots,
            style = interactiveStyle,
        )
        assertFalse(collapsed.text.contains("Secret"))
        assertTrue(collapsed.text.contains(interactiveStyle.labels.spoilerShowPill))
        val inlineCollapsed = collapsed.getStringAnnotations("androidx.compose.foundation.text.inlineContent", 0, collapsed.length)
        assertEquals(1, inlineCollapsed.size)
        assertEquals("s0-emoji-1", inlineCollapsed.single().item)

        val collapsedLinks = collapsed.getLinkAnnotations(0, collapsed.length)
        assertEquals(1, collapsedLinks.size)
        val showClickable = assertIs<LinkAnnotation.Clickable>(collapsedLinks.single().item)
        assertEquals("spoiler", showClickable.tag)
        val showListener = assertNotNull(showClickable.linkInteractionListener)
        showListener.onClick(showClickable)
        assertEquals(1, toggleCalls)

        // Expanded interactive mode reveals spoiler content, inline emoji, trailing emoji slot alignment, surface background, and hide pill
        val expanded = buildRichTextAnnotatedString(
            spoilerWithTrailingEmoji,
            revealSpoiler = true,
            emojiSlots = slots,
            style = interactiveStyle,
        )
        assertTrue(expanded.text.contains("Secret "))
        assertTrue(expanded.text.contains(interactiveStyle.labels.spoilerHidePill))
        assertTrue(expanded.spanStyles.any { it.item.background == interactiveStyle.surfaceVariant })
        val inlineExpanded = expanded.getStringAnnotations("androidx.compose.foundation.text.inlineContent", 0, expanded.length)
        assertEquals(listOf("s0-emoji-0", "s0-emoji-1"), inlineExpanded.map { it.item })

        val expandedLinks = expanded.getLinkAnnotations(0, expanded.length)
        assertEquals(1, expandedLinks.size)
        val hideClickable = assertIs<LinkAnnotation.Clickable>(expandedLinks.single().item)
        assertEquals("spoiler", hideClickable.tag)
        val hideListener = assertNotNull(hideClickable.linkInteractionListener)
        hideListener.onClick(hideClickable)
        assertEquals(2, toggleCalls)

        // TV mode renders static spoiler placeholder without clickable link annotations
        val tvStyle = interactiveStyle.copy(isTv = true)
        val tvCollapsed = buildRichTextAnnotatedString(
            spoilerWithTrailingEmoji,
            revealSpoiler = false,
            emojiSlots = slots,
            style = tvStyle,
        )
        assertTrue(tvCollapsed.text.contains(tvStyle.labels.spoilerShowStatic))
        assertTrue(tvCollapsed.getLinkAnnotations(0, tvCollapsed.length).isEmpty())

        val tvExpanded = buildRichTextAnnotatedString(
            spoilerWithTrailingEmoji,
            revealSpoiler = true,
            emojiSlots = slots,
            style = tvStyle,
        )
        assertTrue(tvExpanded.text.contains("Secret "))
        assertFalse(tvExpanded.text.contains(tvStyle.labels.spoilerHidePill))
        assertTrue(tvExpanded.getLinkAnnotations(0, tvExpanded.length).isEmpty())
    }

    @Test
    fun `buildRichTextAnnotatedString attaches clickable link annotations only for safe urls on non-TV without unrevealed spoilers`() {
        val openedUrls = mutableListOf<String>()
        val lightPrimary = Color(0xFF1A5CC8)
        val style = defaultStyle.copy(primaryColor = lightPrimary, onOpenUrl = { openedUrls += it })

        // Safe HTTPS link
        val safeNodes = listOf(
            CommentRichTextNode.Link("https://bgm.tv/subject/1", listOf(CommentRichTextNode.Text("Bangumi"))),
        )
        val safeBuilt = buildRichTextAnnotatedString(safeNodes, revealSpoiler = false, emojiSlots = emptyList(), style = style)
        assertEquals("Bangumi", safeBuilt.text)
        val safeLinks = safeBuilt.getLinkAnnotations(0, safeBuilt.length)
        assertEquals(1, safeLinks.size)
        val urlClickable = assertIs<LinkAnnotation.Clickable>(safeLinks.single().item)
        assertEquals(lightPrimary, urlClickable.styles?.style?.color)
        assertEquals("url", urlClickable.tag)
        val urlListener = assertNotNull(urlClickable.linkInteractionListener)
        urlListener.onClick(urlClickable)
        assertEquals(listOf("https://bgm.tv/subject/1"), openedUrls)

        // Unsafe javascript: link renders visually without clickable LinkAnnotation
        val unsafeNodes = listOf(
            CommentRichTextNode.Link("javascript:alert(1)", listOf(CommentRichTextNode.Text("Click"))),
        )
        val unsafeBuilt = buildRichTextAnnotatedString(unsafeNodes, revealSpoiler = true, emojiSlots = emptyList(), style = style)
        assertEquals("Click", unsafeBuilt.text)
        assertTrue(unsafeBuilt.getLinkAnnotations(0, unsafeBuilt.length).isEmpty())

        // TV mode suppresses clickable link annotation
        val tvBuilt = buildRichTextAnnotatedString(safeNodes, revealSpoiler = true, emojiSlots = emptyList(), style = style.copy(isTv = true))
        assertTrue(tvBuilt.getLinkAnnotations(0, tvBuilt.length).isEmpty())

        // Link wrapping unrevealed spoiler disables URL click until spoiler is revealed
        val spoilerLinkNodes = listOf(
            CommentRichTextNode.Link(
                "https://bgm.tv/spoiler",
                listOf(CommentRichTextNode.Styled(CommentTextStyle.SPOILER, listOf(CommentRichTextNode.Text("Leak")))),
            ),
        )
        val hiddenSpoilerLink = buildRichTextAnnotatedString(spoilerLinkNodes, revealSpoiler = false, emojiSlots = emptyList(), style = style)
        assertTrue(hiddenSpoilerLink.getLinkAnnotations(0, hiddenSpoilerLink.length).none { (it.item as? LinkAnnotation.Clickable)?.tag == "url" })

        val revealedSpoilerLink = buildRichTextAnnotatedString(spoilerLinkNodes, revealSpoiler = true, emojiSlots = emptyList(), style = style)
        val revealedUrlLinks = revealedSpoilerLink.getLinkAnnotations(0, revealedSpoilerLink.length)
            .mapNotNull { it.item as? LinkAnnotation.Clickable }
            .filter { it.tag == "url" }
        assertEquals(1, revealedUrlLinks.size)
    }

    @Test
    fun `buildRichTextAnnotatedString renders emoji fallbacks and image placeholder policy labels`() {
        val nodes = listOf(
            CommentRichTextNode.Emoji(code = "wave", unicode = "👋"),
            CommentRichTextNode.Emoji(code = "custom_code", imageUrl = null, unicode = null),
            CommentRichTextNode.ImagePlaceholder(null),
            CommentRichTextNode.ImagePlaceholder("https://blocked.example.com/a.png"),
            CommentRichTextNode.ImagePlaceholder("https://auto.example.com/b.png"),
            CommentRichTextNode.ImagePlaceholder("https://click.example.com/c.png"),
        )
        val style = defaultStyle.copy(
            evaluateImagePolicy = { url ->
                when {
                    "blocked" in url -> CommentImageUrlDecision.REJECT
                    "auto" in url -> CommentImageUrlDecision.AUTO_LOAD
                    else -> CommentImageUrlDecision.CLICK_TO_LOAD
                }
            },
        )
        val built = buildRichTextAnnotatedString(nodes, revealSpoiler = false, emojiSlots = emptyList(), style = style)
        assertEquals(
            "👋(custom_code)[Invalid image][Image blocked][Image][Remote image]",
            built.text,
        )
    }

    @Test
    fun `commentContentImageFileStem extracts clean stems and falls back for blank or dot-only segments`() {
        assertEquals("photo_01", commentContentImageFileStem("https://cdn.example.com/images/photo_01.jpg?size=large"))
        assertEquals("archive.tar", commentContentImageFileStem("https://cdn.example.com/files/archive.tar.gz"))
        assertEquals("plainname", commentContentImageFileStem("https://cdn.example.com/plainname"))
        assertEquals("Comment_Image", commentContentImageFileStem("https://cdn.example.com/"))
        assertEquals("Comment_Image", commentContentImageFileStem("https://cdn.example.com/.hidden"))
        assertEquals("Comment_Image", commentContentImageFileStem("https://cdn.example.com/..."))
        assertEquals("Comment_Image", commentContentImageFileStem(""))
    }

    @Test
    fun `detectImageFormat identifies JPEG PNG GIF87a GIF89a WEBP and falls back cleanly on truncated or unknown bytes`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertEquals("jpg" to "image/jpeg", detectImageFormat(jpeg))

        val png = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00,
        )
        assertEquals("png" to "image/png", detectImageFormat(png))

        val gif87a = "GIF87a\u0001\u0000".encodeToByteArray()
        assertEquals("gif" to "image/gif", detectImageFormat(gif87a))

        val gif89a = "GIF89a\u0001\u0000".encodeToByteArray()
        assertEquals("gif" to "image/gif", detectImageFormat(gif89a))

        val webp = "RIFF\u0010\u0000\u0000\u0000WEBPVP8 ".encodeToByteArray()
        assertEquals("webp" to "image/webp", detectImageFormat(webp))

        // Truncated or non-image bytes fall back to PNG
        assertEquals("png" to "image/png", detectImageFormat(byteArrayOf()))
        assertEquals("png" to "image/png", detectImageFormat(byteArrayOf(0xFF.toByte(), 0xD8.toByte())))
        assertEquals("png" to "image/png", detectImageFormat(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A)))
        assertEquals("png" to "image/png", detectImageFormat("GIF89".encodeToByteArray()))
        assertEquals("png" to "image/png", detectImageFormat("GIF88a".encodeToByteArray()))
        assertEquals("png" to "image/png", detectImageFormat("RIFF\u0010\u0000\u0000\u0000WEB".encodeToByteArray()))
        assertEquals("png" to "image/png", detectImageFormat("RIFF\u0010\u0000\u0000\u0000WAVE".encodeToByteArray()))
        assertEquals("png" to "image/png", detectImageFormat("random bytes".encodeToByteArray()))
    }

    @Test
    fun `contentImageHostLabel and resolvePreviewBoxHeightDp handle valid and degenerate inputs`() {
        assertEquals("cdn.example.com", contentImageHostLabel("https://cdn.example.com/a/b.png"))
        val malformedUrl = "https://example.com:notaport/" + "x".repeat(50)
        assertEquals(malformedUrl.take(40), contentImageHostLabel(malformedUrl))

        assertEquals(280.dp, resolvePreviewBoxHeightDp(windowHeightDp = 800.dp, intrinsicRatio = null))
        assertEquals(280.dp, resolvePreviewBoxHeightDp(windowHeightDp = 800.dp, intrinsicRatio = Float.NaN))
        assertEquals(280.dp, resolvePreviewBoxHeightDp(windowHeightDp = 800.dp, intrinsicRatio = -1f))
        assertEquals(320.dp, resolvePreviewBoxHeightDp(windowHeightDp = 800.dp, intrinsicRatio = 1f))
        assertEquals(180.dp, resolvePreviewBoxHeightDp(windowHeightDp = 800.dp, intrinsicRatio = 3f))
        assertEquals(420.dp, resolvePreviewBoxHeightDp(windowHeightDp = 800.dp, intrinsicRatio = 0.5f))
    }
}
