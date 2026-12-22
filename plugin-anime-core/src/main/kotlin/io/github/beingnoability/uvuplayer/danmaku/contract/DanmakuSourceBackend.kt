package io.github.beingnoability.uvuplayer.danmaku.contract

import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.danmaku.source.DanmakuMatchMethod
import io.github.beingnoability.uvuplayer.danmaku.source.FolderDanmakuBinding
import io.github.beingnoability.uvuplayer.domain.MediaIdentitySignals

sealed interface DanmakuBackendError {
    data class RateLimited(val retryAfterSec: Long?) : DanmakuBackendError
    data class AuthError(val detail: String) : DanmakuBackendError
    data class NetworkError(val detail: String) : DanmakuBackendError
}

data class DanmakuSeriesCandidate(
    val seriesId: String,
    val title: String,
    val typeLabel: String? = null,
)

data class DanmakuEpisodeCandidate(
    val episodeId: String,
    val episodeNumber: String? = null,
    val title: String,
)

data class DanmakuManualSelection(
    val providerId: String,
    val episodeId: String,
    val seriesId: String,
    val seriesTitle: String,
    val episodeTitle: String,
    val episodeNumber: String? = null,
)

data class DanmakuMatchedEpisode(
    val providerId: String,
    val episodeId: String,
    val seriesId: String,
    val seriesTitle: String,
    val episodeTitle: String,
    val shiftSec: Int = 0,
    val matchMethod: DanmakuMatchMethod = DanmakuMatchMethod.NONE,
    val ambiguous: Boolean = false,
    /** 可选只读跨源线索（例如 `series_title` / `bangumi_url`），供首播自动匹配期其他域参考。 */
    val crossSourceHints: Map<String, String> = emptyMap(),
)

data class DanmakuAutoMatchRequest(
    val fileName: String,
    val urlOrPath: String,
    val signals: MediaIdentitySignals? = null,
    val seasonHint: Int? = null,
    val episodeHint: Int? = null,
    val episodeOrdinalHint: Int? = null,
    val episodeOffsetHint: Long = 0L,
    val seriesTitleHint: String? = null,
    val externalIds: Map<String, String> = emptyMap(),
    val externalHints: Map<String, String> = emptyMap(),
    val hashProvider: (suspend () -> Pair<Long, String>?)? = null,
)

data class DanmakuBackendMatchOutcome(
    val matched: DanmakuMatchedEpisode? = null,
    val error: DanmakuBackendError? = null,
)

/**
 * 平台无关弹幕后端契约：
 * 任意第三方弹幕源（弹弹play / B 站 / 自建弹幕库等）只需实现本接口，
 * 即可直接复用 UvU 的硬件图集渲染、快捷设置、手动匹配弹窗、单集/目录缓存与显式置空机制。
 */
interface DanmakuSourceBackend {
    val providerId: String
    val displayName: String
    val isConfigured: Boolean
        get() = true

    suspend fun autoMatch(request: DanmakuAutoMatchRequest): DanmakuBackendMatchOutcome

    suspend fun matchFromFolderBinding(
        binding: FolderDanmakuBinding,
        request: DanmakuAutoMatchRequest,
    ): DanmakuBackendMatchOutcome = DanmakuBackendMatchOutcome()

    /** 根据外部只读线索（如其他域首播自动解析出的作品名或外部 ID）尝试补充匹配。 */
    suspend fun matchFromExternalHints(
        request: DanmakuAutoMatchRequest,
    ): DanmakuBackendMatchOutcome = DanmakuBackendMatchOutcome()

    suspend fun fetchDanmaku(episodeId: String): Result<List<DanmakuEntry>>

    suspend fun searchSeries(keyword: String): Result<List<DanmakuSeriesCandidate>>

    suspend fun listEpisodes(seriesId: String): Result<List<DanmakuEpisodeCandidate>>

    /** 按需为已匹配作品补充跨源只读线索（例如从详情接口补取 `bangumi_url`），默认返回空表。 */
    suspend fun resolveCrossSourceHints(seriesId: String): Map<String, String> = emptyMap()

    fun classifyError(t: Throwable?): DanmakuBackendError? =
        t?.let { DanmakuBackendError.NetworkError(it.message ?: "Network error") }
}
