package io.github.beingnoability.uvuplayer.webdav

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.NaturalMediaNameComparator
import io.github.beingnoability.uvuplayer.domain.WebDavSortPreset

/**
 * WebDAV 文件排序器。
 * 底层与 SMB / Local 共用 [NaturalMediaNameComparator]（Android ICU 原生自然数字与系统语言排序）。
 */
object WebDavFileSorter {

    private data class PreparedEntry(
        val entry: MediaEntry,
        val name: NaturalMediaNameComparator.PreparedName,
    )

    fun sort(entries: List<MediaEntry>, preset: WebDavSortPreset): List<MediaEntry> {
        if (entries.size < 2) return entries
        val prepared = entries.map { PreparedEntry(it, NaturalMediaNameComparator.prepareName(it.name)) }
        return prepared.sortedWith(comparator(preset)).map { it.entry }
    }

    /** UI 调用的后台排序契约；回调和状态发布仍在调用者上下文。 */
    internal suspend fun sortInBackground(
        entries: List<MediaEntry>,
        preset: WebDavSortPreset,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): List<MediaEntry> = withContext(dispatcher) { sort(entries, preset) }

    private fun comparator(preset: WebDavSortPreset): Comparator<PreparedEntry> = when (preset) {
        WebDavSortPreset.DEFAULT -> Comparator { a, b ->
            when {
                a.entry.isDirectory && !b.entry.isDirectory -> -1
                !a.entry.isDirectory && b.entry.isDirectory -> 1
                else -> NaturalMediaNameComparator.comparePrepared(a.name, b.name)
            }
        }
        WebDavSortPreset.NAME_ASC -> Comparator { a, b -> NaturalMediaNameComparator.comparePrepared(a.name, b.name) }
        WebDavSortPreset.NAME_DESC -> Comparator { a, b -> NaturalMediaNameComparator.comparePrepared(b.name, a.name) }
        WebDavSortPreset.MODIFIED_DESC -> Comparator { a, b -> compareThenName(b.entry.lastModified, a.entry.lastModified, a.name, b.name) }
        WebDavSortPreset.MODIFIED_ASC -> Comparator { a, b -> compareThenName(a.entry.lastModified, b.entry.lastModified, a.name, b.name) }
        WebDavSortPreset.SIZE_DESC -> Comparator { a, b -> compareThenName(b.entry.size, a.entry.size, a.name, b.name) }
        WebDavSortPreset.SIZE_ASC -> Comparator { a, b -> compareThenName(a.entry.size, b.entry.size, a.name, b.name) }
    }

    /** 数值比较, 相等则名称自然升序 tiebreak。 */
    private fun compareThenName(
        x: Long,
        y: Long,
        a: NaturalMediaNameComparator.PreparedName,
        b: NaturalMediaNameComparator.PreparedName,
    ): Int {
        val c = x.compareTo(y)
        return if (c != 0) c else NaturalMediaNameComparator.comparePrepared(a, b)
    }

    /** 自然排序（遵循系统语言 + 任意长度数字感知，见 [NaturalMediaNameComparator]）。 */
    fun naturalCompare(a: String, b: String): Int = NaturalMediaNameComparator.compare(a, b)
}
