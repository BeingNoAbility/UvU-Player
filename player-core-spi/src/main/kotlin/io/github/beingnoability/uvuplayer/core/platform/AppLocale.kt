package io.github.beingnoability.uvuplayer.core.platform

import android.annotation.SuppressLint
import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import androidx.annotation.StringRes
import io.github.beingnoability.uvuplayer.spi.R
import java.util.Locale

/**
 * 应用内语言选择（零 AppCompat 依赖，兼容 API 26–37 `ComponentActivity` 与 Android 13+ Per-App Locale）。
 */
public enum class AppLanguage(
    public val tag: String,
    @param:StringRes public val labelRes: Int,
) {
    SYSTEM("", R.string.spi_language_system),
    ZH_CN("zh-CN", R.string.spi_language_zh_cn),
    EN("en", R.string.spi_language_en);

    public companion object {
        public fun fromStored(raw: String?): AppLanguage {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return SYSTEM
            return entries.firstOrNull {
                it.name.equals(trimmed, ignoreCase = true) || it.tag.equals(trimmed, ignoreCase = true)
            } ?: when {
                trimmed.startsWith("zh", ignoreCase = true) -> ZH_CN
                trimmed.startsWith("en", ignoreCase = true) -> EN
                else -> SYSTEM
            }
        }
    }
}

/**
 * 同步轻量语言存储（`SharedPreferences`），供 `attachBaseContext()` 同步读取，
 * 同时通过内存缓存与 `localizedContext()` 确保应用级 `ApplicationContext` 在不重启进程时立即反映语种切换。
 */
public object AppLocaleStore {
    private const val PREFS_NAME = "uvu_locale"
    private const val KEY_LANGUAGE = "app_language"

    @Volatile
    private var cachedLanguage: AppLanguage? = null

    public fun get(context: Context): AppLanguage {
        cachedLanguage?.let { return it }
        val stored = runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LANGUAGE, "")
        }.getOrNull()
        val resolved = AppLanguage.fromStored(stored)
        cachedLanguage = resolved
        return resolved
    }

    /**
     * 写入用户选择并同步 API 33+ `LocaleManager` 与 JVM 默认 `Locale`。
     * 返回是否成功落盘。
     */
    public fun set(context: Context, language: AppLanguage): Boolean {
        cachedLanguage = language
        val persisted = runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LANGUAGE, language.tag)
                .commit()
        }.getOrDefault(false)
        syncSystemLocaleManager(context, language)
        Locale.setDefault(resolveEffectiveLocale(language))
        return persisted
    }

    /**
     * API 33+ 启动同步：若用户在 Android 系统设置中修改了本应用专属语言，将其同步到本地轻量缓存。
     */
    public fun syncFromSystemIfPresent(context: Context): AppLanguage {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sysLocales = runCatching {
                context.getSystemService(LocaleManager::class.java)?.applicationLocales
            }.getOrNull()
            if (sysLocales != null && !sysLocales.isEmpty) {
                val firstTag = sysLocales[0]?.toLanguageTag().orEmpty()
                val mapped = AppLanguage.fromStored(firstTag)
                if (mapped != AppLanguage.SYSTEM && mapped != get(context)) {
                    cachedLanguage = mapped
                    runCatching {
                        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            .edit()
                            .putString(KEY_LANGUAGE, mapped.tag)
                            .apply()
                    }
                    Locale.setDefault(resolveEffectiveLocale(mapped))
                    return mapped
                }
            }
        }
        val current = get(context)
        Locale.setDefault(resolveEffectiveLocale(current))
        return current
    }

    public fun resolveEffectiveLocale(language: AppLanguage): Locale {
        return when (language) {
            AppLanguage.ZH_CN -> Locale.forLanguageTag("zh-CN")
            AppLanguage.EN -> Locale.ENGLISH
            AppLanguage.SYSTEM -> {
                val sysLocale = runCatching {
                    val locales = Resources.getSystem()?.configuration?.locales
                    if (locales != null && !locales.isEmpty) locales[0] else null
                }.getOrNull()
                sysLocale ?: Locale.getDefault()
            }
        }
    }

    private fun syncSystemLocaleManager(context: Context, language: AppLanguage) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        runCatching {
            val manager = context.getSystemService(LocaleManager::class.java) ?: return
            val targetList = if (language == AppLanguage.SYSTEM) {
                LocaleList.getEmptyLocaleList()
            } else {
                LocaleList.forLanguageTags(language.tag)
            }
            if (manager.applicationLocales != targetList) {
                manager.applicationLocales = targetList
            }
        }
    }

}

/**
 * 在 `Application` / `MainActivity` / `PlayerActivity` 的 `attachBaseContext()` 中串联调用（先于 TV DPI 归一化）。
 */
// AUDIT: androidApp disables bundle language splitting (bundle.language.enableSplit = false)
@SuppressLint("AppBundleLocaleChanges")
public fun Context.wrapAppLocaleContext(language: AppLanguage = AppLocaleStore.get(this)): Context {
    val targetLocale = AppLocaleStore.resolveEffectiveLocale(language)
    Locale.setDefault(targetLocale)
    val res = runCatching { resources }.getOrNull() ?: return this
    val baseConfig = runCatching { res.configuration }.getOrNull() ?: return this
    val currentLocale = runCatching {
        val locales = baseConfig.locales
        if (!locales.isEmpty) locales[0] else null
    }.getOrNull()
    if (language == AppLanguage.SYSTEM && currentLocale != null &&
        currentLocale.language == targetLocale.language &&
        currentLocale.country == targetLocale.country
    ) {
        return this
    }
    val overrideConfig = Configuration(baseConfig).apply {
        setLocale(targetLocale)
        setLocales(LocaleList(targetLocale))
        setLayoutDirection(targetLocale)
    }
    return runCatching { createConfigurationContext(overrideConfig) }.getOrDefault(this)
}

/**
 * 返回与当前应用语言严格一致的 `Context`，供持有 `applicationContext` 的 ViewModel / Provider / Extension 动态取词，
 * 避免进程内切语言后仍命中旧语种资源。
 */
public fun Context.localizedContext(): Context {
    val language = AppLocaleStore.get(this)
    val targetLocale = AppLocaleStore.resolveEffectiveLocale(language)
    val currentLocale = runCatching {
        val locales = resources?.configuration?.locales
        if (locales != null && !locales.isEmpty) locales[0] else null
    }.getOrNull()
    if (currentLocale != null &&
        currentLocale.language == targetLocale.language &&
        (language != AppLanguage.ZH_CN || currentLocale.country.equals(targetLocale.country, ignoreCase = true))
    ) {
        return this
    }
    return wrapAppLocaleContext(language)
}

/** 从当前应用语言解析字符串资源；在纯 JVM 单测（无真实资源表或 `returnDefaultValues = true` 返回 `null`）下安全返回空串或由调用方提供回退。 */
public fun Context.localizedString(@StringRes resId: Int, vararg args: Any): String =
    runCatching {
        val ctx = localizedContext()
        val raw: String? = if (args.isEmpty()) ctx.getString(resId) else ctx.getString(resId, *args)
        raw.orEmpty()
    }.getOrDefault("")

/** 优先从当前应用语言解析字符串资源，纯 JVM 桩环境自动回退 [fallback]。 */
public fun Context.localizedStringOrFallback(
    @StringRes resId: Int,
    fallback: String,
    vararg args: Any,
): String {
    val resolved = localizedString(resId, *args)
    return resolved.ifEmpty { fallback }
}

/** 解包 `ContextWrapper` 链获取宿主 `Activity`（供设置页切语言后 `recreate()`）。 */
public fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}
