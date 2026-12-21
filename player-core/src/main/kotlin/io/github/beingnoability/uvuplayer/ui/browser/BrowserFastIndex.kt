package io.github.beingnoability.uvuplayer.ui.browser

import android.icu.text.AlphabeticIndex
import android.icu.util.ULocale
import androidx.compose.runtime.Immutable
import io.github.beingnoability.uvuplayer.core.media.MediaEntry

/** 浏览列表的排序形态，用于决定是否启用系统语言快速字母索引。 */
enum class BrowserIndexOrder {
    /** 目录优先，各自按自然名称升序（SMB、Local 及 WebDAV 默认排序）。 */
    DIRS_FIRST_NAME_ASC,
    /** 平铺按自然名称升序（WebDAV NAME_ASC）。 */
    FLAT_NAME_ASC,
    /** 平铺按自然名称降序（WebDAV NAME_DESC）。 */
    FLAT_NAME_DESC,
    /** 非名称排序（按时间/大小），仅显示比例快速滚动轴。 */
    NON_ALPHABETIC,
}

@Immutable
internal data class BrowserIndexSection(
    val label: String,
    val targetIndex: Int,
)

@Immutable
internal data class BrowserFastIndex(
    val totalCount: Int,
    val sections: List<BrowserIndexSection>,
    val useAlphabeticIndex: Boolean,
) {
    val showFastNavigation: Boolean get() = totalCount >= MIN_ITEMS_FOR_FAST_NAV

    /** 按首可见下标二分查找当前高亮的索引桶下标。 */
    fun activeSectionIndexFor(firstVisibleIndex: Int): Int {
        if (sections.isEmpty()) return -1
        var lo = 0
        var hi = sections.lastIndex
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (sections[mid].targetIndex <= firstVisibleIndex) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    companion object {
        const val MIN_ITEMS_FOR_FAST_NAV = 30
        const val MIN_ALPHA_BUCKETS = 4
        val EMPTY = BrowserFastIndex(totalCount = 0, sections = emptyList(), useAlphabeticIndex = false)
    }
}

/**
 * 大目录快速索引构建器：
 * - Android 运行期复用系统内置 ICU [AlphabeticIndex]（`ULocale.getDefault()`），与
 *   `NaturalMediaNameComparator` 共享同一套 CLDR 语言数据（中文 `# A-Z` 全拼、日语五十音、
 *   韩语谚文、欧美拉丁等），零手写字母表、线程安全不可变复用；
 * - 有效索引桶 `< 4`（例如 200 集同前缀剧集全在 `#`）或非名称排序时，自动切回比例快速滚动轴；
 * - 纯 JVM 单测环境自动回落至轻量 ASCII/符号分类器。
 */
internal object BrowserFastIndexBuilder {

    internal data class BucketSample(
        val bucketIndex: Int,
        val label: String,
        val isUnderflow: Boolean = false,
        val isOverflow: Boolean = false,
    )

    private data class CachedIcuIndex(
        val locale: ULocale,
        val index: AlphabeticIndex.ImmutableIndex<Unit>,
        val secondaryStartBucket: Int,
    )

    @Volatile
    private var cachedIcuIndex: CachedIcuIndex? = null

    @Volatile
    private var icuAvailable: Boolean = true

    private fun resolveIcuImmutableIndexOrNull(): CachedIcuIndex? {
        if (!icuAvailable) return null
        return try {
            val locale = ULocale.getDefault()
            val cached = cachedIcuIndex
            if (cached != null && cached.firstMatch(locale)) {
                return cached
            }
            val built = AlphabeticIndex<Unit>(locale).buildImmutableIndex()
            val bucketCount = built.bucketCount
            val seenNormal = HashSet<String>(32)
            var seenAnyNormal = false
            var secondaryStart = bucketCount
            for (b in 0 until bucketCount) {
                val bucket = built.getBucket(b)
                when (bucket.labelType) {
                    AlphabeticIndex.Bucket.LabelType.NORMAL -> {
                        seenAnyNormal = true
                        val lbl = bucket.label.ifBlank { "#" }
                        if (!seenNormal.add(lbl)) {
                            secondaryStart = b
                            break
                        }
                    }
                    AlphabeticIndex.Bucket.LabelType.INFLOW -> {
                        if (seenAnyNormal) {
                            secondaryStart = b
                            break
                        }
                    }
                    else -> Unit
                }
            }
            val wrapped = CachedIcuIndex(
                locale = locale,
                index = built,
                secondaryStartBucket = secondaryStart,
            )
            cachedIcuIndex = wrapped
            wrapped
        } catch (_: LinkageError) {
            icuAvailable = false
            null
        } catch (_: RuntimeException) {
            icuAvailable = false
            null
        }
    }

    private fun CachedIcuIndex.firstMatch(locale: ULocale): Boolean = this.locale == locale

    private fun classifyBucketSample(
        name: String,
        icu: CachedIcuIndex?,
    ): BucketSample {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return BucketSample(bucketIndex = 0, label = "#", isUnderflow = true)
        if (icu != null) {
            val idx = icu.index.getBucketIndex(trimmed)
            val bucket = icu.index.getBucket(idx)
            val label = bucket.label.ifBlank { "#" }
            return when (bucket.labelType) {
                AlphabeticIndex.Bucket.LabelType.UNDERFLOW ->
                    BucketSample(bucketIndex = idx, label = "#", isUnderflow = true)
                AlphabeticIndex.Bucket.LabelType.OVERFLOW ->
                    BucketSample(bucketIndex = idx, label = "⋯", isOverflow = true)
                AlphabeticIndex.Bucket.LabelType.INFLOW ->
                    BucketSample(bucketIndex = idx, label = "⋯", isOverflow = true)
                AlphabeticIndex.Bucket.LabelType.NORMAL ->
                    BucketSample(
                        bucketIndex = idx,
                        label = label,
                        isOverflow = idx >= icu.secondaryStartBucket,
                    )
                else -> BucketSample(bucketIndex = idx, label = "#", isUnderflow = true)
            }
        }
        val first = trimmed[0]
        return when {
            first in 'a'..'z' || first in 'A'..'Z' -> {
                val upper = first.uppercaseChar()
                BucketSample(bucketIndex = (upper - 'A') + 1, label = upper.toString())
            }
            first.isLetter() -> BucketSample(bucketIndex = 27, label = first.uppercaseChar().toString())
            else -> BucketSample(bucketIndex = 0, label = "#", isUnderflow = true)
        }
    }

    private fun isAsciiLatinLabel(label: String): Boolean =
        label.length == 1 && label[0] in 'A'..'Z'

    fun build(
        entries: List<MediaEntry>,
        order: BrowserIndexOrder,
        sampleClassifier: ((String) -> BucketSample)? = null,
    ): BrowserFastIndex {
        val total = entries.size
        if (total < BrowserFastIndex.MIN_ITEMS_FOR_FAST_NAV) {
            return BrowserFastIndex(totalCount = total, sections = emptyList(), useAlphabeticIndex = false)
        }
        if (order == BrowserIndexOrder.NON_ALPHABETIC) {
            return BrowserFastIndex(totalCount = total, sections = emptyList(), useAlphabeticIndex = false)
        }

        val (startIdx, endExclusive) = when (order) {
            BrowserIndexOrder.DIRS_FIRST_NAME_ASC -> {
                val dirCount = entries.indexOfFirst { !it.isDirectory }.let { if (it < 0) total else it }
                val fileCount = total - dirCount
                when {
                    dirCount >= BrowserFastIndex.MIN_ITEMS_FOR_FAST_NAV && dirCount >= fileCount -> 0 to dirCount
                    fileCount >= BrowserFastIndex.MIN_ITEMS_FOR_FAST_NAV -> dirCount to total
                    dirCount >= fileCount -> 0 to dirCount
                    else -> dirCount to total
                }
            }
            BrowserIndexOrder.FLAT_NAME_ASC,
            BrowserIndexOrder.FLAT_NAME_DESC,
            -> 0 to total
            BrowserIndexOrder.NON_ALPHABETIC -> 0 to 0
        }

        val icu = if (sampleClassifier == null) resolveIcuImmutableIndexOrNull() else null
        val descending = order == BrowserIndexOrder.FLAT_NAME_DESC
        val indices: IntProgression = if (descending) {
            (endExclusive - 1) downTo startIdx
        } else {
            startIdx until endExclusive
        }

        // 统一按升序方向扫描（降序时反向遍历再反转结果），从而一套状态机自动处理多文字脚本分段
        // （如 zh_CN 下 CLDR 先排汉字拼音 A..Z 再排拉丁 A..Z）：后段自动归并为单个尾桶（AZ / ⋯），
        // 避免 I / V 等无汉字拼音首字母的拉丁项泄漏到 Z 之后。
        val sections = ArrayList<BrowserIndexSection>(32)
        val seenPrimary = HashSet<String>(32)
        var maxPrimaryBucket = -1
        var secondarySectionIdx = -1

        for (i in indices) {
            val sample = sampleClassifier?.invoke(entries[i].name)
                ?: classifyBucketSample(entries[i].name, icu)

            val entersSecondary = secondarySectionIdx >= 0 ||
                sample.isOverflow ||
                (maxPrimaryBucket >= 0 && !sample.isUnderflow && sample.bucketIndex < maxPrimaryBucket)

            if (entersSecondary) {
                if (secondarySectionIdx < 0) {
                    val trailingLabel = if (isAsciiLatinLabel(sample.label)) "AZ" else "⋯"
                    secondarySectionIdx = sections.size
                    sections += BrowserIndexSection(label = trailingLabel, targetIndex = i)
                } else {
                    val existing = sections[secondarySectionIdx]
                    val upgradedLabel = if (existing.label != "AZ" && isAsciiLatinLabel(sample.label)) "AZ" else existing.label
                    val updatedTarget = if (descending) i else existing.targetIndex
                    if (upgradedLabel != existing.label || updatedTarget != existing.targetIndex) {
                        sections[secondarySectionIdx] = BrowserIndexSection(label = upgradedLabel, targetIndex = updatedTarget)
                    }
                }
                continue
            }

            val label = if (sample.isUnderflow) "#" else sample.label
            if (!sample.isUnderflow && sample.bucketIndex > maxPrimaryBucket) {
                maxPrimaryBucket = sample.bucketIndex
            }
            if (seenPrimary.add(label)) {
                sections += BrowserIndexSection(label = label, targetIndex = i)
            } else if (descending) {
                val lastIdx = sections.indexOfLast { it.label == label }
                if (lastIdx >= 0) {
                    sections[lastIdx] = BrowserIndexSection(label = label, targetIndex = i)
                }
            }
        }

        val orderedSections = if (descending) sections.asReversed() else sections
        val useAlpha = orderedSections.size >= BrowserFastIndex.MIN_ALPHA_BUCKETS
        return BrowserFastIndex(
            totalCount = total,
            sections = if (useAlpha) orderedSections else emptyList(),
            useAlphabeticIndex = useAlpha,
        )
    }
}
