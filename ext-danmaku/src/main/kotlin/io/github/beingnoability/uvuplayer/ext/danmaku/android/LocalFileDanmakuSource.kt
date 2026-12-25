package io.github.beingnoability.uvuplayer.ext.danmaku.android

import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuManualMatchMode
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchContext
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchHit
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchOrigin
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchOutcome
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMode
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSource
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceCapabilities
import io.github.beingnoability.uvuplayer.ext.danmaku.ExternalDanmakuAttachment
import io.github.beingnoability.uvuplayer.ext.danmaku.MatchOriginKind
import io.github.beingnoability.uvuplayer.ext.runtime.SourceRuntimeContext
import io.github.beingnoability.uvuplayer.ext.settings.LocalizedText
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.URI

const val LOCAL_DANMAKU_SOURCE_ID: String = "local"
const val MAX_SIDECAR_DANMAKU_BYTES: Long = 16L * 1024L * 1024L
private const val EXTERNAL_DANMAKU_FETCH_TIMEOUT_MS: Long = 10_000L
private const val MAX_EXTERNAL_DANMAKU_REDIRECTS: Int = 3

/** 标准 XML 弹幕解析器（由 `spec/fixtures/bili_xml.json` 黄金回归夹具守卫）。 */
object BiliXmlParser {
    private val danmuRegex = Regex("""<d p="([^"]*)">([\s\S]*?)</d>""")

    fun parse(xml: String, sourceId: String = LOCAL_DANMAKU_SOURCE_ID): List<DanmakuItem> =
        danmuRegex.findAll(xml).mapNotNull { match ->
            try {
                val p = match.groupValues[1].split(",")
                if (p.size < 4) return@mapNotNull null

                val time = p[0].toDouble()
                val mode = p[1].toInt()
                val fontsize = p[2].toInt()
                val color = p[3].toInt()
                val text = unescapeXml(match.groupValues[2])
                if (text.isBlank()) return@mapNotNull null

                DanmakuItem(
                    timeSec = time,
                    mode = DanmakuMode.fromCode(mode),
                    colorRgb = color,
                    text = text,
                    sourceId = sourceId,
                    fontSize = fontsize,
                )
            } catch (_: NumberFormatException) {
                null
            }
        }.sortedBy { it.timeSec }.toList()

    private fun unescapeXml(s: String): String =
        s.replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
}

/**
 * 通用标准 JSON 弹幕解析器（兼容常见 `p`/`m` 四段结构）：
 * 精确区分 4 段 `p` 字段 `"time,mode,color,userId"`（`p[2]` 为 RGB 颜色、无字号），
 * 同时兼容对象根 `{"comments":[...]}` 与顶层数组 `[...]`。
 */
object StandardJsonDanmakuParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parse(rawJson: String, sourceId: String = LOCAL_DANMAKU_SOURCE_ID): List<DanmakuItem> {
        val root = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
        val array = when (root) {
            is JsonArray -> root
            is JsonObject -> (root["comments"] as? JsonArray) ?: return emptyList()
            else -> return emptyList()
        }
        val items = ArrayList<DanmakuItem>(array.size)
        for (el in array) {
            val obj = el as? JsonObject ?: continue
            val pRaw = (obj["p"] as? JsonPrimitive)?.contentOrNull ?: continue
            val text = (obj["m"] as? JsonPrimitive)?.contentOrNull?.trim() ?: continue
            if (text.isEmpty()) continue
            val parts = pRaw.split(',')
            if (parts.size < 3) continue
            val timeSec = parts[0].trim().toDoubleOrNull() ?: continue
            val modeCode = parts[1].trim().toIntOrNull() ?: 1
            val colorRgb = parts[2].trim().toIntOrNull() ?: 0xFFFFFF
            items += DanmakuItem(
                timeSec = timeSec,
                mode = DanmakuMode.fromCode(modeCode),
                colorRgb = colorRgb,
                text = text,
                sourceId = sourceId,
                fontSize = 25,
            )
        }
        return items.sortedBy { it.timeSec }
    }
}

/** 自动嗅探弹幕格式（标准 XML / 标准 JSON），兼容 BOM 与缺失后缀的外部弹幕。 */
internal fun parseDanmakuPayload(
    bytes: ByteArray,
    formatHint: String = "",
    sourceId: String = LOCAL_DANMAKU_SOURCE_ID,
): List<DanmakuItem> {
    if (bytes.isEmpty()) return emptyList()
    val raw = bytes.decodeToString().removePrefix("\uFEFF")
    val trimmed = raw.trimStart()
    if (trimmed.isEmpty()) return emptyList()
    val lowerHint = formatHint.trim().trimStart('.').lowercase()
    val looksJson = trimmed.startsWith("{") || trimmed.startsWith("[") ||
        lowerHint == "json" || lowerHint.endsWith(".json")
    return if (looksJson) {
        StandardJsonDanmakuParser.parse(trimmed, sourceId).ifEmpty {
            BiliXmlParser.parse(trimmed, sourceId)
        }
    } else {
        BiliXmlParser.parse(trimmed, sourceId).ifEmpty {
            StandardJsonDanmakuParser.parse(trimmed, sourceId)
        }
    }
}

/** 有界流式读取本地弹幕文件（严格不超过 [maxBytes]，杜绝无上限 `File.readText()` 在 32-bit 设备触发 OOM）。 */
internal suspend fun readBoundedLocalBytes(file: File, maxBytes: Long = MAX_SIDECAR_DANMAKU_BYTES): ByteArray? {
    if (!file.isFile || !file.canRead()) return null
    val knownLen = file.length()
    if (knownLen > maxBytes) return null
    return FileInputStream(file).use { input ->
        val out = ByteArrayOutputStream(knownLen.toInt().coerceIn(4096, 65536))
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return@use null
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }
}

/**
 * 内置本地旁挂、外部附带与手动导入弹幕源（默认优先级 0）：
 * - 优先解析外部调用方附带的弹幕（本地/`content://` 经宿主有界暂存 `openBytes`，或远程 `http(s)` 受控拉取）；
 * - 若外部附带缺失或全部失败，平滑回落至本地/SMB/WebDAV 同主干 `.danmaku.xml` / `.xml` / `.danmaku.json` 旁挂探测；
 * - 统一支持 B 站 XML 与弹弹play JSON 双格式自动嗅探。
 */
class LocalFileDanmakuSource(
    private val runtime: SourceRuntimeContext? = null,
) : DanmakuSource {
    override val sourceId: String = LOCAL_DANMAKU_SOURCE_ID
    override val displayName: LocalizedText = LocalizedText(en = "Local Sidecar / XML", zh = "本地旁挂 / XML")
    override val defaultPriority: Int = 0
    override val capabilities: DanmakuSourceCapabilities = DanmakuSourceCapabilities(
        usesFingerprint = false,
        sidecarSuffixes = SIDECAR_SUFFIXES,
        manualMatchMode = DanmakuManualMatchMode.LOCAL_FILE_PICKER,
        localImportMimeTypes = listOf("application/xml", "text/xml", "application/json", "*/*"),
    )

    override suspend fun autoMatch(context: DanmakuMatchContext): DanmakuMatchOutcome {
        // 1. 最高优：外部调用方显式附带的弹幕（仅会话内生效，不写 DanmakuBindingStore）
        for (attachment in context.externalAttachments) {
            currentCoroutineContext().ensureActive()
            val items = loadExternalAttachment(attachment)
            if (items.isNotEmpty()) {
                val label = attachment.displayName.ifBlank { "External Danmaku" }
                return DanmakuMatchOutcome(
                    hit = DanmakuMatchHit(
                        sourceId = sourceId,
                        itemId = "external:$label",
                        seriesTitle = label,
                        itemTitle = "",
                        origin = DanmakuMatchOrigin(
                            kind = MatchOriginKind.EXTERNAL_ATTACHED,
                            detailLabel = attachment.formatHint.takeIf { it.isNotBlank() },
                        ),
                        preloadedItems = items,
                    ),
                )
            }
        }

        // 2. 同目录旁挂弹幕探测
        val sidecar = context.loadSiblingSidecar(SIDECAR_SUFFIXES, MAX_SIDECAR_DANMAKU_BYTES)
            ?: return DanmakuMatchOutcome()
        if (sidecar.bytes.isEmpty()) return DanmakuMatchOutcome()
        val items = parseDanmakuPayload(sidecar.bytes, sidecar.matchedSuffix, sourceId)
        if (items.isEmpty()) return DanmakuMatchOutcome()
        return DanmakuMatchOutcome(
            hit = DanmakuMatchHit(
                sourceId = sourceId,
                itemId = "sidecar:${sidecar.fileName}",
                seriesTitle = sidecar.fileName,
                itemTitle = "",
                origin = DanmakuMatchOrigin(MatchOriginKind.LOCAL_SIDECAR, sidecar.matchedSuffix),
                preloadedItems = items,
            ),
        )
    }

    private suspend fun loadExternalAttachment(attachment: ExternalDanmakuAttachment): List<DanmakuItem> {
        val openBytes = attachment.openBytes
        if (openBytes != null) {
            val bytes = try {
                openBytes(MAX_SIDECAR_DANMAKU_BYTES)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
            if (bytes != null && bytes.isNotEmpty() && bytes.size.toLong() <= MAX_SIDECAR_DANMAKU_BYTES) {
                return parseDanmakuPayload(bytes, attachment.formatHint, sourceId)
            }
        }
        val remoteUrl = attachment.remoteUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val rt = runtime ?: return emptyList()
        val bytes = fetchBoundedRemoteDanmaku(rt, remoteUrl) ?: return emptyList()
        return parseDanmakuPayload(bytes, attachment.formatHint, sourceId)
    }

    private suspend fun fetchBoundedRemoteDanmaku(
        rt: SourceRuntimeContext,
        initialUrl: String,
    ): ByteArray? = withTimeoutOrNull(EXTERNAL_DANMAKU_FETCH_TIMEOUT_MS) {
        val client = rt.httpClient(followRedirects = false)
        var currentUrl = initialUrl
        var wasHttps = initialUrl.startsWith("https://", ignoreCase = true)
        for (hop in 0..MAX_EXTERNAL_DANMAKU_REDIRECTS) {
            currentCoroutineContext().ensureActive()
            val scheme = runCatching { URI(currentUrl).scheme?.lowercase() }.getOrNull() ?: return@withTimeoutOrNull null
            if (scheme != "http" && scheme != "https") return@withTimeoutOrNull null
            if (wasHttps && scheme == "http") return@withTimeoutOrNull null // 严禁 HTTPS -> HTTP 降级
            if (scheme == "https") wasHttps = true

            var nextRedirect: String? = null
            var payload: ByteArray? = null
            val ok = try {
                client.prepareGet(currentUrl).execute { response ->
                    val code = response.status.value
                    if (code in 300..399) {
                        val loc = response.headers[HttpHeaders.Location]?.trim()?.takeIf { it.isNotEmpty() }
                        if (loc != null && hop < MAX_EXTERNAL_DANMAKU_REDIRECTS) {
                            nextRedirect = runCatching { URI(currentUrl).resolve(loc).toString().substringBefore('#') }.getOrNull()
                        }
                        runSuspendCatching { response.bodyAsChannel().cancel(null) }
                        return@execute true
                    }
                    if (code !in 200..299) {
                        runSuspendCatching { response.bodyAsChannel().cancel(null) }
                        return@execute false
                    }
                    val contentLen = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                    if (contentLen != null && contentLen > MAX_SIDECAR_DANMAKU_BYTES) {
                        runSuspendCatching { response.bodyAsChannel().cancel(null) }
                        return@execute false
                    }
                    val channel = response.bodyAsChannel()
                    val out = ByteArrayOutputStream(contentLen?.toInt()?.coerceIn(4096, 65536) ?: 16384)
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = channel.readAvailable(buf, 0, buf.size)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_SIDECAR_DANMAKU_BYTES) {
                            runCatching { channel.cancel(null) }
                            return@execute false
                        }
                        out.write(buf, 0, n)
                    }
                    payload = out.toByteArray()
                    true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                false
            }
            if (!ok) return@withTimeoutOrNull null
            if (payload != null) return@withTimeoutOrNull payload
            val target = nextRedirect ?: return@withTimeoutOrNull null
            currentUrl = target
        }
        null
    }

    override suspend fun fetchDanmaku(itemId: String): Result<List<DanmakuItem>> {
        if (!itemId.startsWith("file:")) return Result.success(emptyList())
        val path = itemId.removePrefix("file:")
        val file = File(path)
        val bytes = readBoundedLocalBytes(file, MAX_SIDECAR_DANMAKU_BYTES) ?: return Result.success(emptyList())
        val suffix = file.name.substringAfterLast('.', "xml").lowercase()
        return Result.success(parseDanmakuPayload(bytes, suffix, sourceId))
    }

    suspend fun parseLocalImportFile(path: String): List<DanmakuItem> {
        val file = File(path)
        val bytes = readBoundedLocalBytes(file, MAX_SIDECAR_DANMAKU_BYTES) ?: return emptyList()
        val suffix = file.name.substringAfterLast('.', "xml").lowercase()
        return parseDanmakuPayload(bytes, suffix, sourceId)
    }

    companion object {
        val SIDECAR_SUFFIXES: List<String> = listOf("danmaku.xml", "xml", "danmaku.json")
    }
}
