package io.github.beingnoability.uvuplayer.bangumi

enum class BangumiCandidateSource {
    EXT_LINKER,
    TITLE_SEARCH,
    ID_LOOKUP,
    SEQUEL_GRAPH,
}

data class BangumiCandidate(
    val subjectId: Long,
    val title: String,
    val originalTitle: String? = null,
    val date: String? = null,
    val type: Int? = null,
    val episodeCount: Int? = null,
    val sources: Set<BangumiCandidateSource>,
    val evidence: String? = null,
    val seasonExact: Boolean = false,
    val platform: String? = null,
    val ratingTotal: Int? = null,
)

/** Bangumi `/v0/subjects/{id}/subjects` 关联条目摘要（用于续集关系图游走）。 */
data class BangumiRelatedSubject(
    val id: Long,
    val type: Int,
    val name: String = "",
    val nameCn: String = "",
    val relation: String = "",
    val date: String? = null,
) {
    val displayTitle: String get() = nameCn.ifBlank { name }
}
