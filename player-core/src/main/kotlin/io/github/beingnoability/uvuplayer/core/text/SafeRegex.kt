package io.github.beingnoability.uvuplayer.core.text

import com.google.re2j.Pattern

internal data class SafeRegexMatch(
    val groupValues: List<String>,
)

/** 使用平台线性时间正则引擎编译不可信表达式。 */
internal class SafeRegex(pattern: String, ignoreCase: Boolean = false) {
    private val delegate = Pattern.compile(pattern, if (ignoreCase) Pattern.CASE_INSENSITIVE else 0)

    fun find(input: String): SafeRegexMatch? {
        val matcher = delegate.matcher(input)
        if (!matcher.find()) return null
        return SafeRegexMatch(
            groupValues = (0..matcher.groupCount()).map { index -> matcher.group(index).orEmpty() },
        )
    }
}
