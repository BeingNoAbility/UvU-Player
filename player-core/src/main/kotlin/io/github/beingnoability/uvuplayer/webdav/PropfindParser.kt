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
    val factory = XmlPullParserFactory.newInstance()
    // 启用 namespace aware，使 getName() 返回不带前缀的 local name，
    // 从而兼容各种前缀写法（D: / d: / 无前缀）
    factory.isNamespaceAware = true
    val parser = factory.newPullParser()
    parser.setInput(StringReader(xml))

    val accumulator = PropfindResponseAccumulator()
    while (parser.eventType != XmlPullParser.END_DOCUMENT) {
        when (parser.eventType) {
            XmlPullParser.START_TAG -> accumulator.onStartTag(parser.name)
            XmlPullParser.TEXT -> accumulator.onText(parser.text)
            XmlPullParser.END_TAG -> accumulator.onEndTag(parser.name)
        }
        parser.next()
    }
    return accumulator.entries
}

private class PropfindResponseAccumulator {
    val entries = mutableListOf<MediaEntry>()

    // ---- 当前 response 块累积状态 ----
    private var currentHref: String? = null
    private var currentDisplayName: String? = null
    private var currentContentLength: Long = 0
    private var currentLastModified: Long = 0
    private var isCollection = false

    // ---- 当前 propstat 块暂存状态 ----
    private var propstatStatus: String? = null
    private var psHasDisplayName = false
    private var psDisplayName: String? = null
    private var psHasContentLength = false
    private var psContentLength = 0L
    private var psHasLastModified = false
    private var psLastModified = 0L
    private var psHasResourcetype = false
    private var psIsCollection = false

    // ---- 状态标记，用于判断当前处于 XML 树的哪一层 ----
    private var insideResponse = false
    private var insidePropstat = false
    private var insideProp = false
    private var insideResourcetype = false

    // textBuf 累积 TEXT 事件内容（某些解析器可能分多次发出 TEXT）
    private val textBuf = StringBuilder()

    fun onStartTag(name: String) {
        when (name) {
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
                textBuf.clear()
            }
            "href" -> {
                if (insideResponse && !insidePropstat && !insideProp) textBuf.clear()
            }
            "propstat" -> {
                if (insideResponse) {
                    insidePropstat = true
                    resetPropstat()
                }
            }
            "status" -> {
                if (insidePropstat && !insideProp) textBuf.clear()
            }
            "prop" -> {
                if (insideResponse) {
                    if (!insidePropstat) resetPropstat()
                    insideProp = true
                }
            }
            "displayname", "getcontentlength", "getlastmodified" -> {
                if (insideProp) textBuf.clear()
            }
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

    fun onText(text: String) {
        textBuf.append(text)
    }

    fun onEndTag(name: String) {
        when (name) {
            "href" -> {
                if (insideResponse && !insidePropstat && !insideProp) {
                    currentHref = textBuf.toString().trim()
                }
                textBuf.clear()
            }
            "status" -> {
                if (insidePropstat && !insideProp) {
                    propstatStatus = textBuf.toString().trim()
                }
                textBuf.clear()
            }
            "displayname" -> {
                if (insideProp) {
                    psHasDisplayName = true
                    psDisplayName = textBuf.toString().trim()
                }
                textBuf.clear()
            }
            "getcontentlength" -> {
                if (insideProp) {
                    psHasContentLength = true
                    psContentLength = textBuf.toString().trim().toLongOrNull() ?: 0L
                }
                textBuf.clear()
            }
            "getlastmodified" -> {
                if (insideProp) {
                    psHasLastModified = true
                    psLastModified = parsePropfindDate(textBuf.toString())
                }
                textBuf.clear()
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

    private fun resetPropstat() {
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

    private fun commitPropstat() {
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
    private fun commitResponse() {
        val href = currentHref ?: return
        // name 优先用 displayname；缺失或「空标签」(<displayname></displayname>)都回退 href 末段。
        val name = currentDisplayName?.ifBlank { null }
            ?: href.trimEnd('/').substringAfterLast('/')
                .ifEmpty { href }

        entries.add(
            MediaEntry(
                name = name,
                path = href, // path 直接使用 href 原始值
                isDirectory = isCollection,
                size = currentContentLength,
                lastModified = currentLastModified,
            ),
        )

        currentHref = null
        currentDisplayName = null
        currentContentLength = 0
        currentLastModified = 0
        isCollection = false
        resetPropstat()
    }
}
