package io.github.beingnoability.uvuplayer.domain

import io.github.beingnoability.uvuplayer.core.player.PlayerConfig

/**
 * 全仓核心设置数值区间与白名单单一真相源：
 * 统一供 `SettingsRepositoryImpl`、`SettingsScreen`、`UvuBackupArchive`、`MpvEngineActor` 与播放抽屉消费，
 * 彻底消除 UI / 存储 / 备份导入之间的区间与枚举漂移。
 */
object SettingBounds {
    val DEFAULT_SPEED_PRESETS: List<Float> = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f, 4f)
    const val DEFAULT_MPV_CACHE_SECS: Int = PlayerConfig.DEFAULT_CACHE_SECS

    const val CACHE_SIZE_MIN_MIB: Int = 16
    const val CACHE_SIZE_MAX_MIB: Int = 256
    const val CONSTRAINED_MEMORY_CACHE_MAX_MIB: Int = 24

    const val VOLUME_BOOST_MIN_PERCENT: Int = 100
    const val VOLUME_BOOST_MAX_PERCENT: Int = 200

    const val LONG_PRESS_SPEED_MIN: Float = 1.25f
    const val LONG_PRESS_SPEED_MAX: Float = 4.0f

    const val DOUBLE_TAP_SEEK_DEFAULT_SECONDS: Int = 10
    val ALLOWED_DOUBLE_TAP_SEEK_SECONDS: List<Int> = listOf(5, 10, 15, 30)

    const val SUBTITLE_SCALE_MIN: Float = 0.5f
    const val SUBTITLE_SCALE_MAX: Float = 2.5f

    const val SUBTITLE_BORDER_MIN: Float = 0f
    const val SUBTITLE_BORDER_MAX: Float = 5f

    const val SUBTITLE_POSITION_MIN: Int = 0
    const val SUBTITLE_POSITION_MAX: Int = 100

    const val SECONDARY_SUBTITLE_SCALE_MIN: Float = 0.5f
    const val SECONDARY_SUBTITLE_SCALE_MAX: Float = 1.5f

    const val HDR_OVERLAY_BRIGHTNESS_MIN: Float = 0.4f
    const val HDR_OVERLAY_BRIGHTNESS_MAX: Float = 1.0f

    const val MAX_TRACK_PATTERN_LEN: Int = 256
    const val MAX_SUBTITLE_FONT_LEN: Int = 128

    val ALLOWED_HWDEC: Set<String> = PlaybackOptionDescriptors.hwdecOptions.map { it.value }.toSet()
    val ALLOWED_AUDIO_OUTPUT: Set<String> = PlaybackOptionDescriptors.audioOutputOptions.map { it.value }.toSet()
    val ALLOWED_SUBTITLE_STYLE_OVERRIDE: Set<String> =
        PlaybackOptionDescriptors.subtitleStyleOverrideOptions.map { it.value }.toSet()
    val ALLOWED_SUBTITLE_LANG_PREFS: Set<String> = setOf("sc", "tc", "none")
    val ALLOWED_MPV_LOG_LEVELS: Set<String> = setOf("error", "warn", "info", "v", "debug", "trace")
    val ALLOWED_APP_LOG_LEVELS: Set<String> = setOf("error", "warn", "info", "debug", "trace")
    val HEX_COLOR_REGEX: Regex = Regex("^#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$")

    fun sanitizeWhitelisted(raw: String?, allowed: Set<String>, fallback: String): String {
        val normalized = raw?.trim().orEmpty()
        return if (normalized in allowed) normalized else fallback
    }

    fun sanitizeLowercaseWhitelisted(raw: String?, allowed: Set<String>, fallback: String): String {
        val normalized = raw?.trim()?.lowercase().orEmpty()
        return if (normalized in allowed) normalized else fallback
    }

    fun sanitizeFiniteFloat(value: Float?, min: Float, max: Float, fallback: Float): Float =
        if (value != null && value.isFinite()) value.coerceIn(min, max) else fallback

    fun sanitizeDoubleTapSeekSeconds(
        value: Int?,
        fallback: Int = DOUBLE_TAP_SEEK_DEFAULT_SECONDS,
    ): Int {
        if (value != null && value in ALLOWED_DOUBLE_TAP_SEEK_SECONDS) return value
        return fallback.takeIf { it in ALLOWED_DOUBLE_TAP_SEEK_SECONDS } ?: DOUBLE_TAP_SEEK_DEFAULT_SECONDS
    }

    fun sanitizeTrackPattern(raw: String?, fallback: String): String {
        val trimmed = raw?.trim() ?: return fallback
        if (trimmed.isEmpty()) return ""
        if (trimmed.length > MAX_TRACK_PATTERN_LEN) return fallback
        return if (runCatching { Regex(trimmed) }.isSuccess) trimmed else fallback
    }
}
