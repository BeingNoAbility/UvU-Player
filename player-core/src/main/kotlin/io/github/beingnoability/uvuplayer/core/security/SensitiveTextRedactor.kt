package io.github.beingnoability.uvuplayer.core.security

private val authorizationPattern = Regex(
    pattern = "(?i)(authorization\\s*[:=]\\s*(?:basic|bearer|digest)\\s+)[^\\s,;\\\"']+",
)
private val secretFieldPattern = Regex(
    pattern = "(?i)((?:\\\"?(?:password|appsecret|proxyapikey|x-emby-token|x-api-key|api[_-]?key|access[_-]?token|token|play[_-]?session[_-]?id|device[_-]?id)\\\"?)" +
        "\\s*[:=]\\s*\\\"?)[^\\s,;&#\\\"']+",
)
private val providerKeyPrefixPattern = Regex(
    pattern = "\\b(?:sk-[A-Za-z0-9_-]{12,}|AIza[0-9A-Za-z_-]{20,})\\b",
)
private val urlUserInfoPattern = Regex(
    pattern = "(?i)([a-z][a-z0-9+.-]*://)[^/@\\s]+@",
)
private val mediaServerResourceUrlPattern = Regex(
    pattern = "(?i)https?://[^\\s\\\"'<>]*/(?:videos|items)/[^\\s\\\"'<>]+",
)
private val loopbackTokenUrlPattern = Regex(
    pattern = "(?i)(http://127\\.0\\.0\\.1:\\d+/)[^/\\s\\\"'<>]+/",
)
private val httpUrlPattern = Regex(
    pattern = "(?i)https?://[^\\s\\\"'<>]+",
)
private val anySchemeUrlPattern = Regex(
    pattern = "(?i)([a-z][a-z0-9+.-]*://)(?:<redacted>@)?([^/\\s\\\"'<>]+)(/[^\\s\\\"'<>]*)?(?:\\?<redacted>)?",
)
private val lanIpv4Pattern = Regex(
    pattern = "\\b(?:10\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}|172\\.(?:1[6-9]|2\\d|3[01])\\.\\d{1,3}\\.\\d{1,3}|192\\.168\\.\\d{1,3}\\.\\d{1,3})\\b",
)
private val storagePathPattern = Regex(
    pattern = "(?:/storage/|/sdcard/|/mnt/|/data/media/)[^\\s\\\"'<>]+",
)
private val contentUriPattern = Regex(
    pattern = "(?i)content://[^\\s\\\"'<>]+",
)

private fun redactUrlQueryAndFragment(url: String): String {
    val queryIndex = url.indexOf('?').takeIf { it >= 0 } ?: Int.MAX_VALUE
    val fragmentIndex = url.indexOf('#').takeIf { it >= 0 } ?: Int.MAX_VALUE
    val sensitiveSuffixIndex = minOf(queryIndex, fragmentIndex)
    return if (sensitiveSuffixIndex == Int.MAX_VALUE) url else url.substring(0, sensitiveSuffixIndex) + "?<redacted>"
}

private fun redactPathToExtensionOnly(path: String): String {
    val clean = path.substringBefore('?').substringBefore('#')
    val lastSeg = clean.substringAfterLast('/')
    val ext = lastSeg.substringAfterLast('.', "").takeIf {
        it.length in 1..6 && it.all { ch -> ch.isLetterOrDigit() } && '.' in lastSeg
    }
    return if (ext != null) "/<path>.$ext" else "/<path>"
}

/** 日志与错误响应体边界兜底脱敏；覆盖 Authorization、X-API-Key、sk-/AIza 密钥及 URL 查询串。 */
fun redactSensitiveText(text: String): String = text
    .replace(mediaServerResourceUrlPattern, "<redacted-media-url>")
    .replace(loopbackTokenUrlPattern, "$1<redacted-token>/")
    // 签名字段没有稳定命名空间；日志里保留 origin/path 已足够定位，任意 query/fragment 一律移除。
    .replace(httpUrlPattern) { match -> redactUrlQueryAndFragment(match.value) }
    .replace(authorizationPattern, "$1<redacted>")
    .replace(secretFieldPattern, "$1<redacted>")
    .replace(providerKeyPrefixPattern, "<redacted-key>")
    .replace(urlUserInfoPattern, "$1<redacted>@")

/**
 * 面向公开 Issue / 诊断分享包的强脱敏：
 * 在 [redactSensitiveText] 基础上进一步移除全部主机名/局域网 IP、媒体文件名（仅保留扩展名）及 `/storage/`、`content://` 路径。
 */
fun redactForPublicDiagnostics(text: String): String = redactSensitiveText(text)
    .replace(contentUriPattern, "content://<redacted>")
    .replace(anySchemeUrlPattern) { match ->
        val scheme = match.groupValues[1]
        val path = match.groupValues[3]
        if (path.isNotEmpty()) "${scheme}<host>${redactPathToExtensionOnly(path)}" else "${scheme}<host>"
    }
    .replace(storagePathPattern) { match ->
        val tail = redactPathToExtensionOnly(match.value)
        "<storage>$tail"
    }
    .replace(lanIpv4Pattern, "<lan-ip>")
