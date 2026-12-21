package io.github.beingnoability.uvuplayer.danmaku.source

import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry

enum class DanmakuMatchMethod {
    BANGUMI_DATABASE,
    DANDANPLAY_DATABASE,
    TMDB_DATABASE,
    TMDB_PATH,
    TMDB_QUICK,
    HASH,
    FILENAME_SEARCH,
    MANUAL,
    NONE,
}

data class DanmakuMatchResult(
    val episodeId: Long,
    val animeId: Long,
    val animeTitle: String,
    val episodeTitle: String,
    val shift: Int,
    val matchMethod: DanmakuMatchMethod = DanmakuMatchMethod.NONE,
)

interface DanmakuSourceProvider {
    suspend fun match(fileName: String, fileHash: String, fileSize: Long): DanmakuMatchResult?
    suspend fun fetch(episodeId: Long): List<DanmakuEntry>
}
