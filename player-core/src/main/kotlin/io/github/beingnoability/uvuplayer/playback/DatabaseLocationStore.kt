package io.github.beingnoability.uvuplayer.playback

import android.content.Context
import androidx.core.content.edit

/**
 * 数据库位置偏好(internal / external), 用 SharedPreferences 同步存。
 *
 * 用 SharedPreferences(非 DataStore) 以便 [UvuDatabaseProvider.get] 同步读取选路径
 * (DataStore 异步, 单例 get 同步场景不便)。
 *
 * - [INTERNAL]: /data/data/<pkg>/databases/ (app 私有, 默认, 隐私高)
 * - [EXTERNAL]: /sdcard/Android/data/<pkg>/files/databases/ (用户可见可管理, 隐私下降)
 *
 * WebDAV 密码等敏感信息存 DataStore(独立于数据库, 始终在 /data), 不随库迁移。
 */
object DatabaseLocationStore {
    const val INTERNAL = "internal"
    const val EXTERNAL = "external"
    private const val PREFS = "uvu_db"
    private const val KEY = "location"

    fun get(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, INTERNAL) ?: INTERNAL

    /** 迁移提交点必须同步确认落盘；false 时调用方保留旧库与旧位置。 */
    fun set(context: Context, value: String): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit(commit = true) { putString(KEY, value) }
        return prefs.getString(KEY, null) == value
    }
}
