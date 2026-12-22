package io.github.beingnoability.uvuplayer.ext.danmaku.android

import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuManualMatchMode
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchContext
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchHit
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchOrigin
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMatchOutcome
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMode
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSource
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceCapabilities
import io.github.beingnoability.uvuplayer.ext.danmaku.MatchOriginKind
import io.github.beingnoability.uvuplayer.ext.settings.LocalizedText
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream

const val LOCAL_DANMAKU_SOURCE_ID: String = "local"
const val MAX_SIDECAR_DANMAKU_BYTES: Long = 16L * 1024L * 1024L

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
 * 内置本地旁挂与手动导入弹幕源（默认优先级 0）：
 * 统一承接本地/SMB/WebDAV 同主干 `.danmaku.xml` / `.xml` 旁挂探测（通过 `SidecarFile.matchedSuffix` 按格式分派）
 * 及手动导入本地弹幕文件。
 */
class LocalFileDanmakuSource : DanmakuSource {
    override val sourceId: String = LOCAL_DANMAKU_SOURCE_ID
    override val displayName: LocalizedText = LocalizedText(en = "Local Sidecar / XML", zh = "本地旁挂 / XML")
    override val defaultPriority: Int = 0
    override val capabilities: DanmakuSourceCapabilities = DanmakuSourceCapabilities(
        usesFingerprint = false,
        sidecarSuffixes = SIDECAR_SUFFIXES,
        manualMatchMode = DanmakuManualMatchMode.LOCAL_FILE_PICKER,
        localImportMimeTypes = listOf("application/xml", "text/xml", "*/*"),
    )

    override suspend fun autoMatch(context: DanmakuMatchContext): DanmakuMatchOutcome {
        val sidecar = context.loadSiblingSidecar(SIDECAR_SUFFIXES, MAX_SIDECAR_DANMAKU_BYTES)
            ?: return DanmakuMatchOutcome()
        if (sidecar.bytes.isEmpty()) return DanmakuMatchOutcome()
        val items = parseBySuffix(sidecar.matchedSuffix, sidecar.bytes)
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

    override suspend fun fetchDanmaku(itemId: String): Result<List<DanmakuItem>> {
        if (!itemId.startsWith("file:")) return Result.success(emptyList())
        val path = itemId.removePrefix("file:")
        val file = File(path)
        val bytes = readBoundedLocalBytes(file, MAX_SIDECAR_DANMAKU_BYTES) ?: return Result.success(emptyList())
        val suffix = file.name.substringAfterLast('.', "xml").lowercase()
        return Result.success(parseBySuffix(suffix, bytes))
    }

    suspend fun parseLocalImportFile(path: String): List<DanmakuItem> {
        val file = File(path)
        val bytes = readBoundedLocalBytes(file, MAX_SIDECAR_DANMAKU_BYTES) ?: return emptyList()
        val suffix = file.name.substringAfterLast('.', "xml").lowercase()
        return parseBySuffix(suffix, bytes)
    }

    private fun parseBySuffix(suffix: String, bytes: ByteArray): List<DanmakuItem> {
        val lower = suffix.trim().trimStart('.').lowercase()
        return when {
            lower == "xml" || lower.endsWith(".xml") -> BiliXmlParser.parse(bytes.decodeToString(), sourceId)
            else -> BiliXmlParser.parse(bytes.decodeToString(), sourceId)
        }
    }

    companion object {
        val SIDECAR_SUFFIXES: List<String> = listOf("danmaku.xml", "xml")
    }
}
