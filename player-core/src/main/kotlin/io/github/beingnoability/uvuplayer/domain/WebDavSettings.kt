package io.github.beingnoability.uvuplayer.domain

/** 跨协议文件排序预设（WebDAV / SMB / Local 共享）。 */
enum class WebDavSortPreset(val value: String, val displayName: String, val description: String) {
    DEFAULT("default", "默认", "文件夹在前, 名称 A-Z"),
    NAME_ASC("name_asc", "名称 A-Z", "所有项目按名称升序"),
    NAME_DESC("name_desc", "名称 Z-A", "所有项目按名称降序"),
    MODIFIED_DESC("modified_desc", "最新修改", "最近修改的项目在前"),
    MODIFIED_ASC("modified_asc", "最旧修改", "最早修改的项目在前"),
    SIZE_DESC("size_desc", "最大文件", "文件大小从大到小"),
    SIZE_ASC("size_asc", "最小文件", "文件大小从小到大");

    companion object {
        fun fromValue(v: String?): WebDavSortPreset =
            entries.firstOrNull { it.value == v } ?: DEFAULT
    }
}

/** 目录搜索目标过滤。 */
enum class WebDavSearchTarget(val value: String, val displayName: String) {
    FOLDER("folder", "文件夹"),
    VIDEO("video", "视频文件");

    companion object {
        val DEFAULT: Set<WebDavSearchTarget> = setOf(FOLDER, VIDEO)
    }
}

/** 合法目录搜索递归深度档位（0 = 仅当前目录，2 / 3 / 5 = 向下递归层级）。 */
val ALLOWED_BROWSER_SEARCH_DEPTH_LIMITS: List<Int> = listOf(0, 2, 3, 5)

/** 将任意历史存储深度值吸附到合法 UI 档位 `{0, 2, 3, 5}`，避免分段控件未选中。 */
fun snapBrowserSearchDepthLimit(raw: Int): Int = when {
    raw <= 0 -> 0
    raw <= 2 -> 2
    raw <= 4 -> 3
    else -> 5
}

fun formatBrowserSearchDepthLabel(depth: Int): String = when (snapBrowserSearchDepthLimit(depth)) {
    0 -> "仅当前"
    2 -> "2 层"
    3 -> "3 层"
    else -> "5 层"
}