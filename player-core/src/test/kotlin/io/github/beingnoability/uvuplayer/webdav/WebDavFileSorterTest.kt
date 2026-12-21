package io.github.beingnoability.uvuplayer.webdav

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.domain.WebDavSortPreset
import kotlin.test.Test
import kotlin.test.assertEquals

class WebDavFileSorterTest {

    @Test
    fun `默认排序保持目录优先和自然名称顺序`() {
        val entries = listOf(
            entry("S10.mkv"),
            entry("目录10", directory = true),
            entry("S2.mkv"),
            entry("目录2", directory = true),
        )

        val sorted = WebDavFileSorter.sort(entries, WebDavSortPreset.DEFAULT)

        assertEquals(listOf("目录2", "目录10", "S2.mkv", "S10.mkv"), sorted.map { it.name })
    }

    @Test
    fun `后台排序保持修改时间相同时的自然名称语义`() = runBlocking {
        val entries = listOf(entry("第10集.mkv", modified = 100), entry("第2集.mkv", modified = 100))

        val sorted = WebDavFileSorter.sortInBackground(
            entries,
            WebDavSortPreset.MODIFIED_DESC,
            Dispatchers.Default,
        )

        assertEquals(listOf("第2集.mkv", "第10集.mkv"), sorted.map { it.name })
    }

    @Test
    fun `超长数字段按任意精度自然数值排序而非溢出退化为字典序`() {
        val entries = listOf(
            entry("S100000000000000000000.mkv"),
            entry("S99999999999999999999.mkv"),
            entry("S10.mkv"),
        )

        val sorted = WebDavFileSorter.sort(entries, WebDavSortPreset.NAME_ASC)

        assertEquals(
            listOf("S10.mkv", "S99999999999999999999.mkv", "S100000000000000000000.mkv"),
            sorted.map { it.name },
        )
    }

    @Test
    fun `数字与符号混排满足 UCA 顺序且大小写与前导零具备确定性全序`() {
        val entries = listOf(entry("2"), entry("-"), entry("ep01.mkv"), entry("ep1.mkv"), entry("b.mkv"), entry("A.mkv"))

        val sorted = WebDavFileSorter.sort(entries, WebDavSortPreset.NAME_ASC)

        assertEquals(listOf("-", "2", "A.mkv", "b.mkv", "ep1.mkv", "ep01.mkv"), sorted.map { it.name })
    }

    @Test
    fun `sortEntriesDirectoriesFirst 保持目录优先与三端统一自然序`() {
        val entries = listOf(
            entry("10.mkv"),
            entry("2.mkv"),
            entry("第10季", directory = true),
            entry("第2季", directory = true),
        )

        val sorted = io.github.beingnoability.uvuplayer.core.media.NaturalMediaNameComparator
            .sortEntriesDirectoriesFirst(entries)

        assertEquals(listOf("第2季", "第10季", "2.mkv", "10.mkv"), sorted.map { it.name })
    }

    private fun entry(name: String, directory: Boolean = false, modified: Long = 0L) = MediaEntry(
        name = name,
        path = "/$name",
        isDirectory = directory,
        lastModified = modified,
    )
}
