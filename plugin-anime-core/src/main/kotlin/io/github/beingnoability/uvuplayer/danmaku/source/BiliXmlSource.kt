package io.github.beingnoability.uvuplayer.danmaku.source

import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuMode
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuSource

object BiliXmlSource {
    private val danmuRegex = Regex("""<d p="([^"]*)">([\s\S]*?)</d>""")

    fun parse(xml: String): List<DanmakuEntry> =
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

                DanmakuEntry(
                    timeSec = time,
                    mode = DanmakuMode.fromCode(mode),
                    color = color,
                    text = text,
                    source = DanmakuSource.BILI,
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
