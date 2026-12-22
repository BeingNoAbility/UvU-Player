package io.github.beingnoability.uvuplayer.webdav

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import java.io.StringReader
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

private val strictRfc1123Formatter = DateTimeFormatter.RFC_1123_DATE_TIME.withResolverStyle(ResolverStyle.STRICT)
private val strictIsoDateTimeFormatter = DateTimeFormatter.ISO_DATE_TIME.withResolverStyle(ResolverStyle.STRICT)

/** 严格解析 WebDAV 日期；DateTimeFormatter.parse 会完整消费输入，不接受尾随垃圾。 */
private fun parsePropfindDate(dateStr: String): Long {
    val text = dateStr.trim()
    if (text.isEmpty()) return 0L
    return runCatching {
        if (text.length >= 5 && text[4] == '-') {
            when (val parsed = strictIsoDateTimeFormatter.parseBest(text, OffsetDateTime::from, LocalDateTime::from)) {
                is OffsetDateTime -> parsed.toInstant().toEpochMilli()
                is LocalDateTime -> parsed.atOffset(ZoneOffset.UTC).toInstant().toEpochMilli()
                else -> error("Unsupported ISO date type")
            }
        } else {
            ZonedDateTime.parse(text, strictRfc1123Formatter).toInstant().toEpochMilli()
        }
    }.getOrDefault(0L)
}

private val propstatStatusCodeRegex = Regex("""\b(\d{3})\b""")

private fun isPropstatSuccess(statusText: String?): Boolean {
    val trimmed = statusText?.trim().orEmpty()
    if (trimmed.isEmpty()) return true
    val code = propstatStatusCodeRegex.find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()
        ?: return false
    return code in 200..299
}

/**
 * 使用 Android XmlPullParser 解析 WebDAV PROPFIND 响应的 actual 实现。
 *
 * 兼容多命名空间前缀（如 <response> / <d:response> / <D:response>），
 * 通过 getName() 获取不带前缀的 local name 进行比较；
 * 对单个 <response> 内的多个 <propstat> 独立暂存属性与出现标记，
 * 仅在状态为 2xx（或省略 <status>）时按“仅覆盖本块实际出现的标签”合并。
 */
fun parsePropfindResponse(xml: String): List<MediaEntry> {
    val entries = mutableListOf<MediaEntry>()
    val factory = XmlPullParserFactory.newInstance()
    // 启用 namespace aware，使 getName() 返回不带前缀的 local name，
    // 从而兼容各种前缀写法（D: / d: / 无前缀）
    factory.isNamespaceAware = true
    val parser = factory.newPullParser()
    parser.setInput(StringReader(xml))

    // ---- 当前 response 块累积状态 ----
    var currentHref: String? = null
    var currentDisplayName: String? = null
    var currentContentLength: Long = 0
    var currentLastModified: Long = 0
    var isCollection = false

    // ---- 当前 propstat 块暂存状态 ----
    var propstatStatus: String? = null
    var psHasDisplayName = false
    var psDisplayName: String? = null
    var psHasContentLength = false
    var psContentLength = 0L
    var psHasLastModified = false
    var psLastModified = 0L
    var psHasResourcetype = false
    var psIsCollection = false

    // ---- 状态标记，用于判断当前处于 XML 树的哪一层 ----
    var insideResponse = false
    var insidePropstat = false
    var insideProp = false
    var insideResourcetype = false

    // textBuf 累积 TEXT 事件内容（某些解析器可能分多次发出 TEXT）
    val textBuf = StringBuilder()

    fun collectedText(): String = textBuf.toString()
    fun resetText() { textBuf.clear() }

    fun resetPropstat() {
        propstatStatus = null
        psHasDisplayName = false
        psDisplayName = null
        psHasContentLength = false
        psContentLength = 0L
        psHasLastModified = false
        psLastModified = 0L
        psHasResourcetype = false
        psIsCollection = false
    }

    fun commitPropstat() {
        if (isPropstatSuccess(propstatStatus)) {
            if (psHasDisplayName) currentDisplayName = psDisplayName
            if (psHasContentLength) currentContentLength = psContentLength
            if (psHasLastModified) currentLastModified = psLastModified
            if (psHasResourcetype) isCollection = psIsCollection
        }
        resetPropstat()
    }

    /**
     * 将当前收集到的 response 数据提交为 MediaEntry，然后重置状态。
     *
     * 注意：不跳过第一个 response。许多 WebDAV 服务器会将请求 URL 自身作为
     * 第一个 response 返回，但此处全部返回，由调用方根据业务逻辑决定是否过滤。
     */
    fun commitResponse() {
        val href = currentHref ?: return
        // name 优先用 displayname；缺失或「空标签」(<displayname></displayname>)都回退 href 末段。
        // ifBlank{null} 关键: 某些服务器返回空 displayname(非缺失), 原 `?:` 只对 null 兜底, 空串会穿透 ->
        // entry.name="" 被调用方过滤 -> 整目录显示为空。合并兜底后空串与缺失等价处理。
        val name = currentDisplayName?.ifBlank { null }
            ?: href.trimEnd('/').substringAfterLast('/')
                .ifEmpty { href }

        entries.add(
            MediaEntry(
                name = name,
                path = href, // path 直接使用 href 原始值
                isDirectory = isCollection,
                size = currentContentLength,
                lastModified = currentLastModified
            )
        )

        currentHref = null
        currentDisplayName = null
        currentContentLength = 0
        currentLastModified = 0
        isCollection = false
        resetPropstat()
    }

    // ---- 主解析循环 ----
    while (parser.eventType != XmlPullParser.END_DOCUMENT) {
        when (parser.eventType) {
            XmlPullParser.START_TAG -> {
                // getName() 返回 local name（不带命名空间前缀）
                when (parser.name) {
                    "response" -> {
                        insideResponse = true
                        insidePropstat = false
                        insideProp = false
                        insideResourcetype = false
                        currentHref = null
                        currentDisplayName = null
                        currentContentLength = 0
                        currentLastModified = 0
                        isCollection = false
                        resetPropstat()
                        resetText()
                    }
                    "href" -> {
                        if (insideResponse && !insidePropstat && !insideProp) resetText()
                    }
                    "propstat" -> {
                        if (insideResponse) {
                            insidePropstat = true
                            resetPropstat()
                        }
                    }
                    "status" -> {
                        if (insidePropstat && !insideProp) resetText()
                    }
                    "prop" -> {
                        if (insideResponse) {
                            if (!insidePropstat) resetPropstat()
                            insideProp = true
                        }
                    }
                    "displayname" -> if (insideProp) resetText()
                    "getcontentlength" -> if (insideProp) resetText()
                    "getlastmodified" -> if (insideProp) resetText()
                    "resourcetype" -> {
                        if (insideProp) {
                            insideResourcetype = true
                            psHasResourcetype = true
                            psIsCollection = false
                        }
                    }
                    "collection" -> {
                        if (insideResourcetype) psIsCollection = true
                    }
                }
            }

            XmlPullParser.TEXT -> {
                // 累积文本值，应对解析器将文本拆分成多个 TEXT 事件的情况
                textBuf.append(parser.text)
            }

            XmlPullParser.END_TAG -> {
                when (parser.name) {
                    "href" -> {
                        if (insideResponse && !insidePropstat && !insideProp) {
                            currentHref = collectedText().trim()
                        }
                        resetText()
                    }
                    "status" -> {
                        if (insidePropstat && !insideProp) {
                            propstatStatus = collectedText().trim()
                        }
                        resetText()
                    }
                    "displayname" -> {
                        if (insideProp) {
                            psHasDisplayName = true
                            psDisplayName = collectedText().trim()
                        }
                        resetText()
                    }
                    "getcontentlength" -> {
                        if (insideProp) {
                            psHasContentLength = true
                            psContentLength = collectedText().trim().toLongOrNull() ?: 0L
                        }
                        resetText()
                    }
                    "getlastmodified" -> {
                        if (insideProp) {
                            psHasLastModified = true
                            psLastModified = parsePropfindDate(collectedText())
                        }
                        resetText()
                    }
                    "resourcetype" -> insideResourcetype = false
                    "prop" -> {
                        if (insideProp && !insidePropstat) {
                            commitPropstat()
                        }
                        insideProp = false
                    }
                    "propstat" -> {
                        if (insidePropstat) {
                            commitPropstat()
                            insidePropstat = false
                            insideProp = false
                            insideResourcetype = false
                        }
                    }
                    "response" -> {
                        commitResponse()
                        insideResponse = false
                        insidePropstat = false
                        insideProp = false
                        insideResourcetype = false
                    }
                }
            }
        }
        parser.next()
    }

    return entries
}
