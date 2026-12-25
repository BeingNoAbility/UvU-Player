package io.github.beingnoability.uvuplayer.archguard.model

import org.jetbrains.kotlin.psi.KtFile
import java.nio.file.Path

enum class RuleId(val code: String) {
    UG_01("UG-01"),
    UG_02("UG-02"),
    UG_03("UG-03"),
    UG_04("UG-04"),
    UG_05("UG-05"),
    UG_06("UG-06"),
    UG_07("UG-07"),
    UG_08("UG-08"),
    UG_09("UG-09"),
    UG_10("UG-10"),
    UG_11("UG-11"),
    UG_12("UG-12"),
    UG_13("UG-13"),
    UG_14("UG-14"),
    UG_15("UG-15"),
    UG_16("UG-16"),
    UG_17("UG-17"),
    UG_18("UG-18"),
    UG_19("UG-19"),
    UG_20("UG-20"),
    ;

    companion object {
        private val byCode: Map<String, RuleId> = entries.associateBy { it.code.uppercase() }

        fun fromCode(code: String): RuleId? = byCode[code.trim().uppercase()]
    }
}

data class Violation(
    val rule: RuleId,
    val path: String,
    val line: Int,
    val message: String,
) : Comparable<Violation> {
    fun format(): String = "[${rule.code}] $path:$line: $message"

    override fun compareTo(other: Violation): Int =
        compareValuesBy(this, other, { it.rule.ordinal }, { it.path }, { it.line }, { it.message })
}

/**
 * Fast O(log N) 1-based line lookup over LF-normalized text.
 */
class LineIndex(private val text: String) {
    private val lineStarts: IntArray = buildLineStarts(text)
    val lines: List<String> by lazy { text.split('\n') }

    val physicalLineCount: Int =
        if (text.isEmpty()) {
            0
        } else {
            val newlines = text.count { it == '\n' }
            if (text.endsWith('\n')) newlines else newlines + 1
        }

    fun lineOfOffset(offset: Int): Int {
        if (text.isEmpty()) return 1
        val clamped = offset.coerceIn(0, text.length)
        var lo = 0
        var hi = lineStarts.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lineStarts[mid] <= clamped) {
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return (hi + 1).coerceAtLeast(1)
    }

    fun lineText(oneBasedLine: Int): String =
        lines.getOrNull(oneBasedLine - 1).orEmpty()

    companion object {
        private fun buildLineStarts(text: String): IntArray {
            val starts = ArrayList<Int>(maxOf(16, text.length / 40))
            starts.add(0)
            for (i in text.indices) {
                if (text[i] == '\n') {
                    starts.add(i + 1)
                }
            }
            return starts.toIntArray()
        }
    }
}

data class ParsedKotlinFile(
    val relativePath: String,
    val absolutePath: Path,
    val moduleName: String?,
    val sourceSet: String?,
    val text: String,
    val lineIndex: LineIndex,
    val ktFile: KtFile,
) {
    val fileName: String
        get() = relativePath.substringAfterLast('/')

    val isMainSource: Boolean
        get() = sourceSet == "main"

    val isTestSource: Boolean
        get() = sourceSet == "test"

    val isNonTestProductionSource: Boolean
        get() = sourceSet in NON_TEST_PRODUCTION_SOURCE_SETS

    companion object {
        val NON_TEST_PRODUCTION_SOURCE_SETS: Set<String> =
            setOf("main", "play", "full", "pure", "debug")
    }
}

data class GuardReport(
    val violations: List<Violation>,
    val updatedApiFiles: List<String>,
    val scannedKotlinFiles: Int,
    val elapsedMs: Long,
)
