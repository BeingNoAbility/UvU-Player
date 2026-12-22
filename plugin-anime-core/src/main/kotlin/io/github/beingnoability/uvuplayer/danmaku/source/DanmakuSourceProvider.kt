package io.github.beingnoability.uvuplayer.danmaku.source

import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.domain.MediaIdentitySignals

enum class DanmakuMatchMethod {
    BANGUMI_DATABASE,
    DANDANPLAY_DATABASE,
    TMDB_DATABASE,
    TMDB_PATH,
    TMDB_QUICK,
    HASH,
    FILENAME_SEARCH,
    MANUAL,
    BILI_XML,
    NONE,
}

data class DanmakuMatchResult(
    val episodeId: Long,
    val animeId: Long,
    val animeTitle: String,
    val episodeTitle: String,
    val shift: Int,
    val matchMethod: DanmakuMatchMethod = DanmakuMatchMethod.NONE,
    val ambiguous: Boolean = false,
)

interface DanmakuSourceProvider {
    suspend fun match(fileName: String, fileHash: String, fileSize: Long): DanmakuMatchResult?
    suspend fun match(
        fileName: String,
        fileHash: String,
        fileSize: Long,
        signals: MediaIdentitySignals?,
        seasonHint: Int?,
        episodeHint: Int?,
    ): DanmakuMatchResult? = match(fileName, fileHash, fileSize)
    suspend fun fetch(episodeId: Long): List<DanmakuEntry>
}
