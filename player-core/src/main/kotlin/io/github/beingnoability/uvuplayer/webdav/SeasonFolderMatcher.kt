package io.github.beingnoability.uvuplayer.webdav

/**
 * 季度子目录匹配（同时支持英文 `Season*` / `S01` 与中文 `第*季` / `1.第一季`）。
 * 通配符: `*` 任意字符, `?` 单个字符。大小写不敏感。
 */
object SeasonFolderMatcher {

    private val DEFAULT_SEASON_REGEX = Regex(
        """^(?:season[\s._-]*\d*.*|s\d{1,3}(?:[\s._-].*)?|(?:\d+[\s._-]+)?第[\p{L}\d一二三四五六七八九十百]+季.*)$""",
        RegexOption.IGNORE_CASE,
    )

    /** 默认季度子目录规则（覆盖 `Season 1`、`Season01`、`S01`、`第一季`、`第1季`、`1.第一季`）。 */
    fun matchesDefault(folderName: String): Boolean {
        val trimmed = folderName.trim()
        if (trimmed.isEmpty()) return false
        return DEFAULT_SEASON_REGEX.matches(trimmed)
    }

    /** 在 [folderNames] 中按默认多语言季度规则匹配子目录：单匹配直取，多匹配按自然排序取首个。 */
    fun findDefaultMatch(folderNames: List<String>): String? {
        val matched = folderNames.filter(::matchesDefault)
        return when {
            matched.isEmpty() -> null
            matched.size == 1 -> matched.first()
            else -> matched.sortedWith(Comparator { a, b -> WebDavFileSorter.naturalCompare(a, b) }).first()
        }
    }

    /** 通配符 [pattern] 是否匹配 [folderName]。空模式返回 false。 */
    fun matches(pattern: String, folderName: String): Boolean {
        if (pattern.isEmpty()) return false
        val regex = buildString {
            append('^')
            for (ch in pattern) when (ch) {
                '*' -> append(".*")
                '?' -> append('.')
                '.', '(', ')', '[', ']', '{', '}', '+', '^', '$', '|', '\\' -> { append('\\'); append(ch) }
                else -> append(ch)
            }
            append('$')
        }
        return runCatching { Regex(regex, RegexOption.IGNORE_CASE).matches(folderName) }.getOrDefault(false)
    }

    /**
     * 在 [folderNames] 中找匹配 [pattern] 的文件夹:
     * 单匹配直取; 多匹配按自然排序取第一个; 无匹配返回 null。
     */
    fun findMatch(pattern: String, folderNames: List<String>): String? {
        if (pattern.isEmpty()) return null
        val matched = folderNames.filter { matches(pattern, it) }
        return when {
            matched.isEmpty() -> null
            matched.size == 1 -> matched.first()
            else -> matched.sortedWith(Comparator { a, b -> WebDavFileSorter.naturalCompare(a, b) }).first()
        }
    }
}