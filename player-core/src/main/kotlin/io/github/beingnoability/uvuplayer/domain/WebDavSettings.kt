package io.github.beingnoability.uvuplayer.domain

import android.content.Context
import androidx.annotation.StringRes
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback

/** 跨协议文件排序预设（WebDAV / SMB / Local 共享）。 */
enum class WebDavSortPreset(
    val value: String,
    @param:StringRes val displayNameRes: Int,
    @param:StringRes val descriptionRes: Int,
) {
    DEFAULT("default", R.string.enum_sort_default, R.string.enum_sort_default_desc),
    NAME_ASC("name_asc", R.string.enum_sort_name_asc, R.string.enum_sort_name_asc_desc),
    NAME_DESC("name_desc", R.string.enum_sort_name_desc, R.string.enum_sort_name_desc_desc),
    MODIFIED_DESC("modified_desc", R.string.enum_sort_modified_desc, R.string.enum_sort_modified_desc_desc),
    MODIFIED_ASC("modified_asc", R.string.enum_sort_modified_asc, R.string.enum_sort_modified_asc_desc),
    SIZE_DESC("size_desc", R.string.enum_sort_size_desc, R.string.enum_sort_size_desc_desc),
    SIZE_ASC("size_asc", R.string.enum_sort_size_asc, R.string.enum_sort_size_asc_desc);

    companion object {
        fun fromValue(v: String?): WebDavSortPreset =
            entries.firstOrNull { it.value == v } ?: DEFAULT
    }
}

/** 目录搜索目标过滤。 */
enum class WebDavSearchTarget(
    val value: String,
    @param:StringRes val displayNameRes: Int,
) {
    FOLDER("folder", R.string.enum_search_target_folder),
    VIDEO("video", R.string.enum_search_target_video);

    companion object {
        val DEFAULT: Set<WebDavSearchTarget> = setOf(FOLDER, VIDEO)
    }
}

/** 跨协议目录搜索默认保护常量（WebDAV / SMB 共用）。 */
object BrowserSearchDefaults {
    const val DEFAULT_SEARCH_TIMEOUT_SECONDS: Int = 30
    const val DEFAULT_SEARCH_REQUEST_INTERVAL_MS: Int = 100
    const val DEFAULT_SEARCH_MAX_RESULTS: Int = 500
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

fun formatBrowserSearchDepthLabel(context: Context, depth: Int): String {
    val snapped = snapBrowserSearchDepthLimit(depth)
    return if (snapped == 0) {
        context.localizedStringOrFallback(R.string.enum_search_depth_current, "Current only")
    } else {
        context.localizedStringOrFallback(R.string.enum_search_depth_levels, "$snapped levels", snapped)
    }
}
