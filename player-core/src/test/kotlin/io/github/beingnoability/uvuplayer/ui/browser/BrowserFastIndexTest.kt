package io.github.beingnoability.uvuplayer.ui.browser

import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowserFastIndexTest {

    @Test
    fun `小目录低于 30 项时不展示快速导航条`() {
        val entries = (1..29).map { dir("Dir$it") }

        val index = BrowserFastIndexBuilder.build(entries, BrowserIndexOrder.DIRS_FIRST_NAME_ASC)

        assertFalse(index.showFastNavigation)
        assertFalse(index.useAlphabeticIndex)
        assertTrue(index.sections.isEmpty())
    }

    @Test
    fun `名称排序且有效桶不少于 4 个时启用字母索引并支持二分反查`() {
        val names = buildList {
            repeat(5) { add("0${it}ep") }
            repeat(8) { add("Alpha$it") }
            repeat(8) { add("Beta$it") }
            repeat(8) { add("Gamma$it") }
            repeat(8) { add("Zeta$it") }
        }
        val entries = names.map { dir(it) }

        val index = BrowserFastIndexBuilder.build(entries, BrowserIndexOrder.DIRS_FIRST_NAME_ASC)

        assertTrue(index.showFastNavigation)
        assertTrue(index.useAlphabeticIndex)
        assertEquals(
            listOf(
                BrowserIndexSection("#", 0),
                BrowserIndexSection("A", 5),
                BrowserIndexSection("B", 13),
                BrowserIndexSection("G", 21),
                BrowserIndexSection("Z", 29),
            ),
            index.sections,
        )
        assertEquals(0, index.activeSectionIndexFor(0))
        assertEquals(0, index.activeSectionIndexFor(4))
        assertEquals(1, index.activeSectionIndexFor(5))
        assertEquals(2, index.activeSectionIndexFor(20))
        assertEquals(4, index.activeSectionIndexFor(36))
    }

    @Test
    fun `同前缀大剧集不足 4 个有效桶时自动退化为比例快速滚动轴`() {
        val entries = (1..200).map { file("[DBD-Raws][Gintama][$it].mkv") }

        val index = BrowserFastIndexBuilder.build(entries, BrowserIndexOrder.DIRS_FIRST_NAME_ASC)

        assertTrue(index.showFastNavigation)
        assertFalse(index.useAlphabeticIndex)
        assertTrue(index.sections.isEmpty())
    }

    @Test
    fun `按时间或大小排序时仅启用比例滚动轴不显示字母索引`() {
        val entries = ('A'..'Z').flatMap { ch -> listOf(file("${ch}1.mkv"), file("${ch}2.mkv")) }

        val index = BrowserFastIndexBuilder.build(entries, BrowserIndexOrder.NON_ALPHABETIC)

        assertTrue(index.showFastNavigation)
        assertFalse(index.useAlphabeticIndex)
        assertTrue(index.sections.isEmpty())
    }

    @Test
    fun `目录优先模式下当视频占绝对主导时索引指向正确偏移下标`() {
        val dirs = listOf(dir("Fonts"), dir("SP"))
        val files = listOf("Alpha", "Beta", "Delta", "Gamma", "Omega").flatMap { prefix ->
            (1..7).map { file("$prefix-$it.mkv") }
        }
        val entries = dirs + files

        val index = BrowserFastIndexBuilder.build(entries, BrowserIndexOrder.DIRS_FIRST_NAME_ASC)

        assertTrue(index.useAlphabeticIndex)
        assertEquals(2, index.sections.first { it.label == "A" }.targetIndex)
        assertEquals(9, index.sections.first { it.label == "B" }.targetIndex)
        assertEquals(30, index.sections.first { it.label == "O" }.targetIndex)
    }

    @Test
    fun `名称降序平铺模式保持降序桶单调递增目标下标`() {
        val entries = listOf("Zeta", "Gamma", "Beta", "Alpha").flatMap { prefix ->
            (1..8).map { file("$prefix-$it.mkv") }
        }

        val index = BrowserFastIndexBuilder.build(entries, BrowserIndexOrder.FLAT_NAME_DESC)

        assertTrue(index.useAlphabeticIndex)
        assertEquals(listOf("Z", "G", "B", "A"), index.sections.map { it.label })
        assertEquals(listOf(0, 8, 16, 24), index.sections.map { it.targetIndex })
    }

    @Test
    fun `中文优先后接拉丁脚本时自动归并为尾部AZ桶而不泄漏乱序IV`() {
        val entries = buildList {
            repeat(5) { add(dir("0${it}数字")) }
            repeat(6) { add(dir("阿$it")) }
            repeat(6) { add(dir("甘$it")) }
            repeat(6) { add(dir("再$it")) }
            repeat(4) { add(dir("AIR$it")) }
            repeat(4) { add(dir("ISLAND$it")) }
            repeat(4) { add(dir("Vivy$it")) }
        }
        val classifier: (String) -> BrowserFastIndexBuilder.BucketSample = { name ->
            when {
                name.startsWith("0") -> BrowserFastIndexBuilder.BucketSample(0, "#", isUnderflow = true)
                name.startsWith("阿") -> BrowserFastIndexBuilder.BucketSample(1, "A")
                name.startsWith("甘") -> BrowserFastIndexBuilder.BucketSample(7, "G")
                name.startsWith("再") -> BrowserFastIndexBuilder.BucketSample(26, "Z")
                name.startsWith("AIR") -> BrowserFastIndexBuilder.BucketSample(1, "A")
                name.startsWith("ISLAND") -> BrowserFastIndexBuilder.BucketSample(9, "I")
                else -> BrowserFastIndexBuilder.BucketSample(22, "V")
            }
        }

        val asc = BrowserFastIndexBuilder.build(entries, BrowserIndexOrder.DIRS_FIRST_NAME_ASC, classifier)
        assertEquals(
            listOf(
                BrowserIndexSection("#", 0),
                BrowserIndexSection("A", 5),
                BrowserIndexSection("G", 11),
                BrowserIndexSection("Z", 17),
                BrowserIndexSection("AZ", 23),
            ),
            asc.sections,
        )

        val desc = BrowserFastIndexBuilder.build(entries.asReversed(), BrowserIndexOrder.FLAT_NAME_DESC, classifier)
        assertEquals(
            listOf(
                BrowserIndexSection("AZ", 0),
                BrowserIndexSection("Z", 12),
                BrowserIndexSection("G", 18),
                BrowserIndexSection("A", 24),
                BrowserIndexSection("#", 30),
            ),
            desc.sections,
        )
    }

    @Test
    fun `非拉丁溢出脚本尾部统一归并为省略号桶`() {
        val entries = buildList {
            repeat(7) { add(dir("Alpha$it")) }
            repeat(7) { add(dir("Beta$it")) }
            repeat(7) { add(dir("Gamma$it")) }
            repeat(7) { add(dir("Zeta$it")) }
            repeat(6) { add(dir("アニメ$it")) }
        }
        val classifier: (String) -> BrowserFastIndexBuilder.BucketSample = { name ->
            when {
                name.startsWith("アニメ") -> BrowserFastIndexBuilder.BucketSample(27, "⋯", isOverflow = true)
                else -> BrowserFastIndexBuilder.BucketSample((name[0] - 'A') + 1, name[0].toString())
            }
        }

        val index = BrowserFastIndexBuilder.build(entries, BrowserIndexOrder.FLAT_NAME_ASC, classifier)
        assertEquals(
            listOf(
                BrowserIndexSection("A", 0),
                BrowserIndexSection("B", 7),
                BrowserIndexSection("G", 14),
                BrowserIndexSection("Z", 21),
                BrowserIndexSection("⋯", 28),
            ),
            index.sections,
        )
    }

    private fun dir(name: String) = MediaEntry(name = name, path = "/$name/", isDirectory = true)
    private fun file(name: String) = MediaEntry(name = name, path = "/$name", isDirectory = false)
}
