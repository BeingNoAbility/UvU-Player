package io.github.beingnoability.uvuplayer.danmaku.source

import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuMode
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuSource
import io.github.beingnoability.uvuplayer.plugin.internal.runPluginCatching

class DandanplaySourceProvider(
    private val api: DandanplayApi,
) : DanmakuSourceProvider {

    override suspend fun match(fileName: String, fileHash: String, fileSize: Long): DanmakuMatchResult? =
        runPluginCatching {
            val resp = api.match(fileName, fileHash, fileSize)
            if (!resp.isMatched) return@runPluginCatching null
            resp.matches.firstOrNull()?.let {
                DanmakuMatchResult(
                    episodeId = it.episodeId,
                    animeId = it.animeId,
                    animeTitle = it.animeTitle,
                    episodeTitle = it.episodeTitle,
                    shift = it.shift,
                    matchMethod = DanmakuMatchMethod.HASH,
                )
            }
        }.getOrNull()

    override suspend fun fetch(episodeId: Long): List<DanmakuEntry> =
        runPluginCatching {
            val resp = api.comment(episodeId, withRelated = true)
            resp.comments.mapNotNull { parseComment(it) }.sortedBy { it.timeSec }
        }.getOrDefault(emptyList())

    private fun parseComment(c: DandanplayComment): DanmakuEntry? {
        val p = c.p.split(",")
        if (p.size < 3) return null
        val time = p[0].toDoubleOrNull() ?: return null
        val mode = DanmakuMode.fromCode(p[1].toIntOrNull() ?: 1)
        val color = p[2].toIntOrNull() ?: 16777215
        return DanmakuEntry(
            timeSec = time,
            mode = mode,
            color = color,
            text = c.m,
            source = DanmakuSource.DANDANPLAY,
            fontSize = null,
        )
    }
}
