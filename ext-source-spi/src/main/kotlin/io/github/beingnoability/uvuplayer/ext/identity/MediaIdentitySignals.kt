package io.github.beingnoability.uvuplayer.ext.identity

/**
 * 顶级媒体库分类提示（平台无关，各外部源自行映射至目标目录类别）。
 */
public enum class MediaCategoryHint {
    ANIME,
    REAL,
    MOVIE,
    AUTO,
}

/** 作品形态提示（防止 TV/剧场版/OVA 跨形态误绑，也用于目录共识缓存读取防误用）。 */
public enum class MediaFormHint {
    TV,
    MOVIE,
    OVA,
    SP,
    UNKNOWN,
}

/**
 * 从脱敏逻辑路径、文件名与同目录视频列表一次性解析出的结构化媒体身份信号，
 * 行为受 `spec/fixtures/media_identity_signals.json` 黄金回归夹具守卫。
 */
public data class MediaIdentitySignals(
    val fileName: String,
    val logicalPath: String,
    val categoryHint: MediaCategoryHint,
    val mediaFormHint: MediaFormHint,
    val seriesRoot: String,
    val arcSubtitle: String?,
    val seasonHint: Int?,
    val isFinalSeason: Boolean,
    val episodeHint: Int?,
    val yearHint: Int?,
    val queryCandidates: List<String>,
    val regularSiblingCount: Int,
    val siblingMinEpisode: Int?,
    val siblingMaxEpisode: Int?,
    val isHeterogeneousFolder: Boolean,
    val normalizedParentDir: String,
    val isGenericFolder: Boolean,
    val partHint: Int? = null,
    val isSpecial: Boolean = false,
    val specialIndex: Int? = null,
    val episodeDecimalHint: Double? = null,
)
