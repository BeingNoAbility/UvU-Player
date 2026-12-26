package io.github.beingnoability.uvuplayer.core.player

/**
 * MPV 播放器配置。`init()` 前通过 `setOptionString` 应用；运行时可改项通过 `PlayerEngine` 的 setter 热切换。
 */
data class PlayerConfig(
    val hwdec: String = "mediacodec",
    val audioOutput: String = "audiotrack",
    val audioPassthroughMode: AudioPassthroughMode = AudioPassthroughMode.AUTO,
    val stereoDownmixMode: io.github.beingnoability.uvuplayer.domain.StereoDownmixMode =
        io.github.beingnoability.uvuplayer.domain.StereoDownmixMode.OFF,
    val maxSpeed: Float = 16f,
    val minSpeed: Float = 0.1f,
    val cacheSize: Int = 64,
    /** 是否启用诊断日志（默认 false -> libmpv 1.1.0 设为 requestLogMessages("no") 阻断默认原始 logcat 泄漏）。 */
    val enableLogs: Boolean = false,
    /** mpv log-level（error/warn/info/v/debug/trace），仅 enableLogs=true 时生效。 */
    val logLevel: String = "info",

    // === 字幕 ===
    /** sub-codepage：字幕编码自动检测。 */
    val subCodepage: String = "auto",
    /** 以下字幕样式在 native init 完成后、load 前应用，并由 HDR reinit 复用。 */
    val subtitleFont: String = "",
    val subtitleFontDir: String? = null,
    val subtitleScale: Float = 1.0f,
    val subtitleColor: String = "#FFFFFFFF",
    val subtitleBorderSize: Float = 2.0f,
    val subtitleBold: Boolean = false,
    val subtitleStyleOverride: String = "no",
    val subtitlePosition: Int = 100,
    val subtitleBackgroundBox: Boolean = false,
    val secondarySubtitlePosition: Int = 0,
    val secondarySubtitleScale: Float = 0.85f,
) {
    override fun toString(): String =
        "PlayerConfig(hwdec=$hwdec, audioOutput=$audioOutput, cacheSize=$cacheSize, " +
            "enableLogs=$enableLogs, logLevel=$logLevel)"

    companion object {
        const val DEFAULT_CACHE_SECS: Int = 20
    }
}
