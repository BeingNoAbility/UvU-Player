package io.github.beingnoability.uvuplayer.core.media

import android.icu.text.CollationKey as IcuCollationKey
import android.icu.text.Collator as IcuCollator
import android.icu.text.RuleBasedCollator as IcuRuleBasedCollator
import android.icu.util.ULocale
import java.text.CollationKey as JvmCollationKey
import java.text.Collator as JvmCollator
import java.util.Locale

/**
 * 全数据源（WebDAV / SMB / Local）共用的自然名称比较器：
 * - Android 运行期（API 26+）直接使用系统内置 ICU [android.icu.text.RuleBasedCollator]，
 *   完全遵循当前系统语言（`ULocale.getDefault()`），开启 Unicode UCA 原生自然数字排序
 *   （`isNumericCollation = true`，支持任意长度数字与全语种 CLDR 规则，如中文全拼、日语五十音等），
 *   通过 `freeze()` 实现多线程无锁复用，并以 `CollationKey` 预编码加速千级目录排序；
 * - 纯 JVM 单元测试环境（无 Android Framework ICU 实现时）自动回落至逐位大数自然比较 +
 *   `java.text.Collator.getInstance(Locale.getDefault())`。
 */
object NaturalMediaNameComparator {

    private val tokenRegex = Regex("(\\d+)|(\\D+)")

    @Volatile
    private var cachedIcu: Pair<ULocale, IcuCollator>? = null

    @Volatile
    private var icuAvailable: Boolean = true

    internal sealed interface PreparedName {
        val raw: String
    }

    private data class IcuPreparedName(
        override val raw: String,
        val key: IcuCollationKey,
    ) : PreparedName

    private data class JvmToken(
        val raw: String,
        val digitsNormalized: String?,
        val sortKey: JvmCollationKey,
    )

    private data class JvmPreparedName(
        override val raw: String,
        val tokens: List<JvmToken>,
    ) : PreparedName

    private fun resolveIcuCollatorOrNull(): IcuCollator? {
        if (!icuAvailable) return null
        return try {
            val locale = ULocale.getDefault()
            val cached = cachedIcu
            if (cached != null && cached.first == locale) {
                return cached.second
            }
            val instance = IcuCollator.getInstance(locale).apply {
                strength = IcuCollator.SECONDARY
                (this as? IcuRuleBasedCollator)?.setNumericCollation(true)
                freeze()
            }
            cachedIcu = locale to instance
            instance
        } catch (_: LinkageError) {
            icuAvailable = false
            null
        } catch (_: RuntimeException) {
            // 纯 JVM 单测（无 Robolectric）下 android.jar stub 会抛 "Method ... not mocked"
            icuAvailable = false
            null
        }
    }

    private fun newJvmCollator(): JvmCollator =
        JvmCollator.getInstance(Locale.getDefault()).apply {
            strength = JvmCollator.SECONDARY
        }

    internal fun prepareName(s: String): PreparedName {
        resolveIcuCollatorOrNull()?.let { icu ->
            return IcuPreparedName(raw = s, key = icu.getCollationKey(s))
        }
        return prepareJvmName(s, newJvmCollator())
    }

    private fun prepareJvmName(s: String, collator: JvmCollator): JvmPreparedName {
        val tokens = tokenRegex.findAll(s).map { match ->
            val raw = match.value
            val digits = if (raw[0] in '0'..'9') raw.trimStart('0').ifEmpty { "0" } else null
            JvmToken(raw = raw, digitsNormalized = digits, sortKey = collator.getCollationKey(raw))
        }.toList()
        return JvmPreparedName(raw = s, tokens = tokens)
    }

    internal fun comparePrepared(a: PreparedName, b: PreparedName): Int {
        if (a is IcuPreparedName && b is IcuPreparedName) {
            val c = a.key.compareTo(b.key)
            return if (c != 0) c else a.raw.compareTo(b.raw)
        }
        if (a is JvmPreparedName && b is JvmPreparedName) {
            return compareJvmPrepared(a, b)
        }
        return a.raw.compareTo(b.raw)
    }

    private fun compareJvmPrepared(a: JvmPreparedName, b: JvmPreparedName): Int {
        val ta = a.tokens
        val tb = b.tokens
        val n = minOf(ta.size, tb.size)
        for (i in 0 until n) {
            val pa = ta[i]
            val pb = tb[i]
            val c = if (pa.digitsNormalized != null && pb.digitsNormalized != null) {
                val lenCmp = pa.digitsNormalized.length.compareTo(pb.digitsNormalized.length)
                if (lenCmp != 0) {
                    lenCmp
                } else {
                    val valCmp = pa.digitsNormalized.compareTo(pb.digitsNormalized)
                    if (valCmp != 0) valCmp else pa.raw.length.compareTo(pb.raw.length)
                }
            } else {
                pa.sortKey.compareTo(pb.sortKey)
            }
            if (c != 0) return c
        }
        val sizeCmp = ta.size.compareTo(tb.size)
        return if (sizeCmp != 0) sizeCmp else a.raw.compareTo(b.raw)
    }

    fun compare(a: String, b: String): Int = comparePrepared(prepareName(a), prepareName(b))

    fun sortEntriesByName(entries: List<MediaEntry>): List<MediaEntry> {
        if (entries.size < 2) return entries
        val icu = resolveIcuCollatorOrNull()
        val jvm = if (icu == null) newJvmCollator() else null
        return entries
            .map { entry ->
                val prepared: PreparedName = if (icu != null) {
                    IcuPreparedName(entry.name, icu.getCollationKey(entry.name))
                } else {
                    prepareJvmName(entry.name, jvm!!)
                }
                entry to prepared
            }
            .sortedWith { a, b -> comparePrepared(a.second, b.second) }
            .map { it.first }
    }

    fun sortEntriesDirectoriesFirst(entries: List<MediaEntry>): List<MediaEntry> {
        if (entries.size < 2) return entries
        val icu = resolveIcuCollatorOrNull()
        val jvm = if (icu == null) newJvmCollator() else null
        return entries
            .map { entry ->
                val prepared: PreparedName = if (icu != null) {
                    IcuPreparedName(entry.name, icu.getCollationKey(entry.name))
                } else {
                    prepareJvmName(entry.name, jvm!!)
                }
                entry to prepared
            }
            .sortedWith { a, b ->
                when {
                    a.first.isDirectory && !b.first.isDirectory -> -1
                    !a.first.isDirectory && b.first.isDirectory -> 1
                    else -> comparePrepared(a.second, b.second)
                }
            }
            .map { it.first }
    }
}
