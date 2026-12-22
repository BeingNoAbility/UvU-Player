package io.github.beingnoability.uvuplayer.domain

/** 跨源只读线索的标准键名（仅在首播自动匹配阶段温和传递，严禁用于跨平台手动覆盖）。 */
object CrossSourceHintKeys {
    const val SERIES_TITLE = "series_title"
    const val BANGUMI_URL = "bangumi_url"
    const val BANGUMI_SUBJECT_ID = "bangumi_subject_id"
}
