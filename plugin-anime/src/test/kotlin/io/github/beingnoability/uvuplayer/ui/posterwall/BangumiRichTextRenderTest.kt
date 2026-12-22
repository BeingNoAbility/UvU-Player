package io.github.beingnoability.uvuplayer.ui.posterwall

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.bangumi.BangumiImageUrlPolicy
import io.github.beingnoability.uvuplayer.bangumi.OFFICIAL_BANGUMI_ENDPOINTS
import io.github.beingnoability.uvuplayer.bangumi.bangumiContentImageUrlPolicy
import io.github.beingnoability.uvuplayer.bangumi.comment.bangumiEmojiImagePath
import io.github.beingnoability.uvuplayer.comment.contract.CommentImageUrlDecision
import io.github.beingnoability.uvuplayer.comment.contract.CommentRichTextNode
import io.github.beingnoability.uvuplayer.comment.contract.CommentTextStyle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val INLINE_CONTENT_TAG = "androidx.compose.foundation.text.inlineContent"

class BangumiRichTextRenderTest {

    private fun text(value: String) = CommentRichTextNode.Text(value)
    private fun emoji(code: String) = CommentRichTextNode.Emoji(code)
    private fun img(url: String?) = CommentRichTextNode.ImagePlaceholder(url)
    private fun spoiler(vararg children: CommentRichTextNode) =
        CommentRichTextNode.Styled(CommentTextStyle.SPOILER, children.toList())

    private fun quote(vararg children: CommentRichTextNode) =
        CommentRichTextNode.Styled(CommentTextStyle.QUOTE, children.toList())

    private fun inlineIds(annotated: AnnotatedString): List<String> =
        annotated.getStringAnnotations(INLINE_CONTENT_TAG, 0, annotated.length).map { it.item }

    private fun bangumiImagePolicy(url: String): CommentImageUrlDecision =
        when (bangumiContentImageUrlPolicy(url, OFFICIAL_BANGUMI_ENDPOINTS.allowedAvatarHosts)) {
            BangumiImageUrlPolicy.AUTO_LOAD -> CommentImageUrlDecision.AUTO_LOAD
            BangumiImageUrlPolicy.CLICK_TO_LOAD -> CommentImageUrlDecision.CLICK_TO_LOAD
            BangumiImageUrlPolicy.REJECT -> CommentImageUrlDecision.REJECT
        }

    @Test
    fun `顶层图片在文本间切分为三段`() {
        val segments = splitRichTextSegments(
            listOf(text("开头"), img("https://lain.bgm.tv/pic/a.png"), text("结尾")),
        )
        assertEquals(3, segments.size)
        assertIs<RichTextSegment.TextPart>(segments[0])
        assertEquals(
            "https://lain.bgm.tv/pic/a.png",
            assertIs<RichTextSegment.ImagePart>(segments[1]).url,
        )
        assertIs<RichTextSegment.TextPart>(segments[2])
    }

    @Test
    fun `开头即图片不产出空文本段`() {
        val segments = splitRichTextSegments(listOf(img("https://lain.bgm.tv/pic/b.png"), text("后面")))
        assertEquals(2, segments.size)
        assertIs<RichTextSegment.ImagePart>(segments[0])
        assertIs<RichTextSegment.TextPart>(segments[1])
    }

    @Test
    fun `结尾即图片不产出空文本段`() {
        val segments = splitRichTextSegments(listOf(text("开头"), img("https://lain.bgm.tv/pic/c.png")))
        assertEquals(2, segments.size)
        assertIs<RichTextSegment.TextPart>(segments[0])
        assertIs<RichTextSegment.ImagePart>(segments[1])
    }

    @Test
    fun `连续两图产出相邻两个图片段`() {
        val segments = splitRichTextSegments(
            listOf(img("https://lain.bgm.tv/pic/a.png"), img("https://lain.bgm.tv/pic/b.png")),
        )
        assertEquals(2, segments.size)
        assertIs<RichTextSegment.ImagePart>(segments[0])
        assertIs<RichTextSegment.ImagePart>(segments[1])
    }

    @Test
    fun `quote 内嵌套图片留在文本段`() {
        val nested = img("https://lain.bgm.tv/pic/n.png")
        val segments = splitRichTextSegments(listOf(quote(nested)))
        val part = assertIs<RichTextSegment.TextPart>(segments.single())
        val styled = assertIs<CommentRichTextNode.Styled>(part.nodes.single())
        assertEquals(CommentTextStyle.QUOTE, styled.style)
        assertEquals(nested, styled.children.single())
    }

    @Test
    fun `spoiler 内嵌套图片留在文本段`() {
        val nested = img("https://lain.bgm.tv/pic/n.png")
        val segments = splitRichTextSegments(listOf(spoiler(nested)))
        val part = assertIs<RichTextSegment.TextPart>(segments.single())
        val styled = assertIs<CommentRichTextNode.Styled>(part.nodes.single())
        assertEquals(CommentTextStyle.SPOILER, styled.style)
        assertEquals(nested, styled.children.single())
    }

    @Test
    fun `url 为 null 的图片占位不切分`() {
        val segments = splitRichTextSegments(listOf(text("a"), img(null), text("b")))
        val part = assertIs<RichTextSegment.TextPart>(segments.single())
        assertEquals(3, part.nodes.size)
        assertEquals(img(null), part.nodes[1])
    }

    @Test
    fun `无图片产出单个文本段`() {
        val segments = splitRichTextSegments(listOf(text("a"), emoji("bgm24")))
        assertIs<RichTextSegment.TextPart>(segments.single())
    }

    @Test
    fun `bgm24 入槽且拼接站内路径`() {
        val slots = collectEmojiSlots(listOf(emoji("bgm24")), "https://lain.bgm.tv", ::bangumiEmojiImagePath)
        assertEquals(1, slots.size)
        assertEquals("emoji-0", slots.single().contentId)
        assertEquals("bgm24", slots.single().code)
        assertEquals("https://lain.bgm.tv/img/smiles/tv/01.gif", slots.single().url)
    }

    @Test
    fun `无效区间与畸形表情码不入槽`() {
        val slots = collectEmojiSlots(
            listOf(emoji("bgm150"), emoji("musume_119"), emoji("bgm24a")),
            "https://lain.bgm.tv",
            ::bangumiEmojiImagePath,
        )
        assertTrue(slots.isEmpty())
    }

    @Test
    fun `同 code 重复出现各自独立槽`() {
        val slots = collectEmojiSlots(listOf(emoji("bgm24"), emoji("bgm24")), "https://lain.bgm.tv", ::bangumiEmojiImagePath)
        assertEquals(2, slots.size)
        assertEquals(listOf("emoji-0", "emoji-1"), slots.map { it.contentId })
        assertEquals(slots[0].url, slots[1].url)
    }

    @Test
    fun `base 带尾斜杠不产生双斜杠`() {
        val slots = collectEmojiSlots(listOf(emoji("bgm24")), "https://lain.bgm.tv/", ::bangumiEmojiImagePath)
        assertEquals("https://lain.bgm.tv/img/smiles/tv/01.gif", slots.single().url)
    }

    @Test
    fun `槽位按全树先序产出且无效表情不占槽`() {
        val nodes = listOf(spoiler(emoji("bgm150"), emoji("bgm24")), emoji("bgm25"))
        val slots = collectEmojiSlots(nodes, "https://lain.bgm.tv", ::bangumiEmojiImagePath)
        assertEquals(listOf("bgm24", "bgm25"), slots.map { it.code })
        assertEquals(listOf("emoji-0", "emoji-1"), slots.map { it.contentId })
    }

    private fun build(nodes: List<CommentRichTextNode>, revealSpoiler: Boolean): AnnotatedString =
        buildRichTextAnnotatedString(
            nodes = nodes,
            revealSpoiler = revealSpoiler,
            emojiSlots = collectEmojiSlots(nodes, "https://lain.bgm.tv", ::bangumiEmojiImagePath),
            onSurfaceVariant = Color(0xFF444444),
            surfaceVariant = Color(0xFF222222),
            evaluateImagePolicy = ::bangumiImagePolicy,
            resolveEmojiPath = ::bangumiEmojiImagePath,
        )

    @Test
    fun `spoiler 隐藏时其后可见表情 id 不错位`() {
        val nodes = listOf(spoiler(emoji("bgm24")), emoji("bgm25"), emoji("bgm26"))
        val hidden = build(nodes, revealSpoiler = false)
        assertTrue(hidden.text.contains("[Tap to reveal spoiler]"))
        assertFalse(hidden.text.contains("(bgm24)"))
        assertTrue(hidden.text.contains("(bgm25)"))
        assertTrue(hidden.text.contains("(bgm26)"))
        assertEquals(listOf("emoji-1", "emoji-2"), inlineIds(hidden))

        val revealed = build(nodes, revealSpoiler = true)
        assertFalse(revealed.text.contains("[Tap to reveal spoiler]"))
        assertEquals(listOf("emoji-0", "emoji-1", "emoji-2"), inlineIds(revealed))
    }

    @Test
    fun `spoiler 隐藏时不含子树文本内容`() {
        val nodes = listOf(spoiler(text("秘密内容"), emoji("bgm24")), text("可见"))
        val hidden = build(nodes, revealSpoiler = false)
        assertTrue(hidden.text.contains("[Tap to reveal spoiler]"))
        assertFalse(hidden.text.contains("秘密内容"))
        assertTrue(hidden.text.contains("可见"))
        assertTrue(inlineIds(hidden).isEmpty())

        val revealed = build(nodes, revealSpoiler = true)
        assertTrue(revealed.text.contains("秘密内容"))
        assertEquals(listOf("emoji-0"), inlineIds(revealed))
    }

    @Test
    fun `无效表情输出文本回退不占位`() {
        val nodes = listOf(text("哈哈"), emoji("bgm150"), text("之后"))
        val annotated = build(nodes, revealSpoiler = false)
        assertEquals("哈哈(bgm150)之后", annotated.text)
        assertTrue(inlineIds(annotated).isEmpty())
    }

    @Test
    fun `有效表情渲染为 inline content`() {
        val nodes = listOf(text("前"), emoji("bgm24"), text("后"))
        val annotated = build(nodes, revealSpoiler = false)
        assertEquals(listOf("emoji-0"), inlineIds(annotated))
        assertTrue(annotated.text.contains("(bgm24)"))
    }

    @Test
    fun `嵌套图片占位渲染为图片文本`() {
        val nodes = listOf(quote(img("https://lain.bgm.tv/pic/n.png")), img(null))
        val annotated = build(nodes, revealSpoiler = false)
        assertTrue(annotated.text.contains("[Image]"))
        assertTrue(annotated.text.contains("[Invalid image]"))
        assertTrue(inlineIds(annotated).isEmpty())
    }

    @Test
    fun `纯文本长度统计字符数emoji与嵌套图片各算1`() {
        val nodes = listOf(
            text("你好"),
            emoji("bgm24"),
            spoiler(text("abc"), img("https://lain.bgm.tv/pic/x.png")),
            quote(text("xy")),
        )
        assertEquals(9, richTextPlainLength(nodes))
    }

    @Test
    fun `空列表长度为0`() {
        assertEquals(0, richTextPlainLength(emptyList()))
    }

    @Test
    fun `长文本跨多节点截断且截断点补省略号`() {
        val result = truncatedRichTextNodes(listOf(text("aaaa"), text("bbbb")), maxChars = 3)
        assertEquals(1, result.size)
        assertEquals("aaa…", assertIs<CommentRichTextNode.Text>(result.single()).value)
    }

    @Test
    fun `截断点恰在节点边界时最后一个Text补省略号`() {
        val result = truncatedRichTextNodes(listOf(text("ab"), text("cde")), maxChars = 2)
        assertEquals(1, result.size)
        assertEquals("ab…", assertIs<CommentRichTextNode.Text>(result.single()).value)
    }

    @Test
    fun `恰好等于预算时返回完整无省略号`() {
        val nodes = listOf(text("abc"), emoji("bgm24"))
        val result = truncatedRichTextNodes(nodes, maxChars = 4)
        assertEquals(nodes, result)
    }

    @Test
    fun `完全超预算的Styled节点被丢弃`() {
        val result = truncatedRichTextNodes(listOf(text("aa"), quote(text("bb")), text("c")), maxChars = 2)
        assertTrue(result.none { it is CommentRichTextNode.Styled })
        assertEquals(1, result.size)
        assertEquals("aa…", assertIs<CommentRichTextNode.Text>(result.single()).value)
    }

    @Test
    fun `多文本段各含表情时槽位contentId跨段唯一`() {
        val segmented = splitRichTextSegmentsWithSlots(
            listOf(text("哈哈"), emoji("bgm38"), img("https://lain.bgm.tv/pic/a.png"), text("草"), emoji("bgm24")),
            emojiBaseUrl = "https://lain.bgm.tv",
            resolveEmojiPath = ::bangumiEmojiImagePath,
        )
        assertEquals(3, segmented.size)
        val slots = segmented.flatMap { it.emojiSlots }
        assertEquals(2, slots.size)
        assertEquals(slots.size, slots.map { it.contentId }.toSet().size)
        assertEquals("bgm38", slots[0].code)
        assertEquals("bgm24", slots[1].code)
    }

    @Test
    fun `按文件魔数识别图片格式扩展名与MIME`() {
        assertEquals("jpg" to "image/jpeg", detectImageFormat(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertEquals(
            "png" to "image/png",
            detectImageFormat(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)),
        )
        assertEquals("gif" to "image/gif", detectImageFormat("GIF89a1234".encodeToByteArray()))
        assertEquals("gif" to "image/gif", detectImageFormat("GIF87a1234".encodeToByteArray()))
        assertEquals("webp" to "image/webp", detectImageFormat("RIFF\u0000\u0000\u0000\u0000WEBP".encodeToByteArray()))
        assertEquals("png" to "image/png", detectImageFormat(byteArrayOf(0x01, 0x02)))
        assertEquals("png" to "image/png", detectImageFormat(byteArrayOf()))
    }

    @Test
    fun `评论大图预览高度在首帧即确定且受窗口高度约束不为零`() {
        assertEquals(180.dp, resolvePreviewBoxHeightDp(windowHeightDp = 800.dp, intrinsicRatio = 16f / 9f))
        assertEquals(320.dp, resolvePreviewBoxHeightDp(windowHeightDp = 800.dp, intrinsicRatio = 1f))
        assertEquals(420.dp, resolvePreviewBoxHeightDp(windowHeightDp = 900.dp, intrinsicRatio = 0.5f))
        assertEquals(200.dp, resolvePreviewBoxHeightDp(windowHeightDp = 300.dp, intrinsicRatio = 0.5f))
        assertEquals(280.dp, resolvePreviewBoxHeightDp(windowHeightDp = 800.dp, intrinsicRatio = null))
        assertEquals(280.dp, resolvePreviewBoxHeightDp(windowHeightDp = 800.dp, intrinsicRatio = Float.NaN))
    }

    @Test
    fun `外部链接安全解析仅放行带主机的HTTP和HTTPS且LinkAnnotation区分手机与TV`() {
        assertEquals("https://bgm.tv/subject/400602", parseSafeExternalHttpUrl("  https://bgm.tv/subject/400602 "))
        assertEquals("http://example.com/a?x=1", parseSafeExternalHttpUrl("http://example.com/a?x=1"))
        assertEquals(null, parseSafeExternalHttpUrl("javascript:alert(1)"))
        assertEquals(null, parseSafeExternalHttpUrl("file:///etc/passwd"))
        assertEquals(null, parseSafeExternalHttpUrl("https://"))
        assertEquals(null, parseSafeExternalHttpUrl(""))

        val nodes = listOf(
            CommentRichTextNode.Link("https://bgm.tv/subject/1", listOf(text("条目"))),
            text(" "),
            spoiler(text("剧透内容")),
        )
        val mobile = buildRichTextAnnotatedString(
            nodes = nodes,
            revealSpoiler = false,
            emojiSlots = emptyList(),
            onSurfaceVariant = Color.Gray,
            surfaceVariant = Color.DarkGray,
            isTv = false,
            onOpenUrl = {},
            onToggleSpoiler = {},
        )
        assertEquals(2, mobile.getLinkAnnotations(0, mobile.length).size)

        val tv = buildRichTextAnnotatedString(
            nodes = nodes,
            revealSpoiler = false,
            emojiSlots = emptyList(),
            onSurfaceVariant = Color.Gray,
            surfaceVariant = Color.DarkGray,
            isTv = true,
            onOpenUrl = {},
            onToggleSpoiler = {},
        )
        assertEquals(0, tv.getLinkAnnotations(0, tv.length).size)
    }

    @Test
    fun `展开剧透内嵌外链不产生重叠LinkAnnotation且高危与超长URL被拒绝`() {
        assertEquals(null, parseSafeExternalHttpUrl("https://bgm.tv@evil.example/subject/1"))
        assertEquals(null, parseSafeExternalHttpUrl("https://user:pass@bgm.tv/subject/1"))
        assertEquals(null, parseSafeExternalHttpUrl("https://bgm.tv/" + "a".repeat(2050)))

        val spoilerWithLink = listOf(
            spoiler(
                text("剧透前置 "),
                CommentRichTextNode.Link("https://bgm.tv/subject/400602", listOf(text("参考条目"))),
            ),
        )
        val revealed = buildRichTextAnnotatedString(
            nodes = spoilerWithLink,
            revealSpoiler = true,
            emojiSlots = emptyList(),
            onSurfaceVariant = Color.Gray,
            surfaceVariant = Color.DarkGray,
            isTv = false,
            onOpenUrl = {},
            onToggleSpoiler = {},
        )
        val revealedLinks = revealed.getLinkAnnotations(0, revealed.length)
        assertEquals(2, revealedLinks.size, "expected separate url + collapse-spoiler LinkAnnotations")
        assertTrue(
            revealedLinks[0].end <= revealedLinks[1].start || revealedLinks[1].end <= revealedLinks[0].start,
            "LinkAnnotations inside revealed spoiler must not overlap: $revealedLinks",
        )
        assertTrue(revealed.text.contains("[Hide spoiler]"))

        val linkWrappingHiddenSpoiler = listOf(
            CommentRichTextNode.Link("https://bgm.tv/subject/1", listOf(spoiler(text("隐藏秘密")))),
        )
        val hiddenWrapped = buildRichTextAnnotatedString(
            nodes = linkWrappingHiddenSpoiler,
            revealSpoiler = false,
            emojiSlots = emptyList(),
            onSurfaceVariant = Color.Gray,
            surfaceVariant = Color.DarkGray,
            isTv = false,
            onOpenUrl = {},
            onToggleSpoiler = {},
        )
        assertEquals(1, hiddenWrapped.getLinkAnnotations(0, hiddenWrapped.length).size)
    }
}
