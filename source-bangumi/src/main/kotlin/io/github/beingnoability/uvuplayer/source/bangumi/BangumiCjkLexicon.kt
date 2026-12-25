package io.github.beingnoability.uvuplayer.source.bangumi

/**
 * Pure CJK lexicon terms used by Bangumi subject/sequel attribution and platform scoring.
 */
internal object BangumiCjkLexicon {
    const val RELATION_SEQUEL: String = "续集"
    const val MOVIE_TERM_SC: String = "剧场版"
    const val MOVIE_TERM_TC: String = "劇場版"
    const val FINAL_SEASON_TERM: String = "最终季"
    const val FINALE_ARC_TERM: String = "完结篇"

    val MOVIE_PLATFORMS: Set<String> = setOf("剧场版", "电影")
    val TV_SERIES_PLATFORMS: Set<String> = setOf(
        "TV", "WEB", "日剧", "美剧", "华语剧", "欧美剧", "韩剧", "英剧", "港剧", "台剧", "电视剧", "网剧",
    )

    fun isMovieTitle(displayTitle: String, originalName: String): Boolean =
        displayTitle.contains(MOVIE_TERM_SC) ||
            originalName.contains(MOVIE_TERM_TC) ||
            originalName.contains("Movie", ignoreCase = true)

    fun isFinalSeasonFoldedText(foldedLower: String): Boolean =
        foldedLower.contains(FINAL_SEASON_TERM) ||
            foldedLower.contains(FINALE_ARC_TERM) ||
            foldedLower.contains("final")

    fun parsePartToken(tokenUpper: String): Int? = when (tokenUpper) {
        "I", "1", "01", "一" -> 1
        "II", "2", "02", "二" -> 2
        "III", "3", "03", "三" -> 3
        "IV", "4", "04", "四" -> 4
        else -> tokenUpper.toIntOrNull()?.takeIf { it in 1..9 }
    }
}
