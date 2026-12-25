package io.github.beingnoability.uvuplayer.domain

import androidx.annotation.StringRes
import io.github.beingnoability.uvuplayer.uikit.R

/** 外观主题模式（手机默认跟随系统，TV 默认深色）。 */
public enum class ThemeMode(@param:StringRes public val labelRes: Int) {
    SYSTEM(R.string.uikit_theme_system),
    LIGHT(R.string.uikit_theme_light),
    DARK(R.string.uikit_theme_dark);

    public companion object {
        public fun fromStored(value: String?, fallback: ThemeMode): ThemeMode =
            value?.let { raw -> runCatching { valueOf(raw) }.getOrNull() } ?: fallback
    }
}
