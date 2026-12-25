package io.github.beingnoability.uvuplayer.ext.identity

import com.google.re2j.Pattern
import io.github.beingnoability.uvuplayer.ext.runtime.SourceCrypto

/** 线性时间 RE2J 安全正则包装，彻底免疫用户自定义正则 ReDoS。 */
public class SafeRegex(pattern: String, ignoreCase: Boolean = false) {
    private val delegate = Pattern.compile(pattern, if (ignoreCase) Pattern.CASE_INSENSITIVE else 0)

    public fun find(input: String): RegexMatch? {
        val matcher = delegate.matcher(input)
        if (!matcher.find()) return null
        return RegexMatch(
            groupValues = (0..matcher.groupCount()).map { index -> matcher.group(index).orEmpty() },
        )
    }

    public fun matches(input: String): Boolean = delegate.matcher(input).matches()
}

public data class RegexMatch(
    val groupValues: List<String>,
)

public const val MAX_USER_REGEX_LENGTH: Int = 256

/** 校验用户提供的正则表达式长度与 RE2J 语法合法性；通过返回 null，否则返回错误原因。 */
public fun validateSafeRegexPattern(pattern: String, maxLength: Int = MAX_USER_REGEX_LENGTH): String? {
    if (pattern.length > maxLength) return "Pattern length exceeds $maxLength"
    if (pattern.isBlank()) return null
    return try {
        Pattern.compile(pattern, Pattern.CASE_INSENSITIVE)
        null
    } catch (e: Exception) {
        e.message ?: "Invalid regular expression"
    }
}

/** 构造带来源作用域的稳定目录缓存键（隔离不同连接/服务器上的同名目录）。 */
public fun buildScopedFolderCacheKey(sourceScope: String, normalizedParentDir: String): String? {
    val dir = normalizedParentDir.trim().replace('\\', '/').trim('/')
    if (dir.isEmpty()) return null
    val scope = sourceScope.trim().lowercase()
    return "folder:" + SourceCrypto.sha256Hex("$scope|${dir.lowercase()}")
}

/** 根据媒体 providerId 与 mediaKey 推导标准来源作用域（供目录缓存与绑定复用）。 */
public fun resolveMediaSourceScope(providerId: String?, mediaKey: String): String {
    val prefix = providerId?.trim()?.uppercase().orEmpty()
    if (mediaKey.startsWith("webdav:", ignoreCase = true) || mediaKey.startsWith("smb:", ignoreCase = true)) {
        val parts = mediaKey.split(':')
        if (parts.size >= 2 && parts[1].isNotBlank()) {
            return "${parts[0].uppercase()}:${parts[1]}"
        }
    }
    return prefix.ifBlank { "DEFAULT" }
}

/**
 * 跨扩展只读线索标准键名规范（100% 平台无关）：
 * 任意弹幕源或评论源均可向 `SessionSignalBus` 发布或消费，永不触发跨扩展写操作。
 */
public object StandardHintKeys {
    public const val SERIES_TITLE: String = "series_title"
    public const val YEAR: String = "year"
    public const val EXT_ID_PREFIX: String = "ext_id:"
    public const val EXT_URL_PREFIX: String = "ext_url:"

    public fun externalId(namespace: String): String = "$EXT_ID_PREFIX${namespace.trim().lowercase()}"

    public fun externalUrl(namespace: String): String = "$EXT_URL_PREFIX${namespace.trim().lowercase()}"
}
