package io.github.beingnoability.uvuplayer.core.player

import android.util.Log
import java.util.Locale

internal data class DecoderDiagEvent(
    val engine: PlaybackEngineKind,
    val videoCodec: String?,
    val videoDecoder: String?,
    val isHw: Boolean,
    val audioMode: String,
    val audioCodec: String?,
    val width: Int,
    val height: Int,
    val fps: Double,
    val hdr: String,
)

/**
 * 门控式单行脱敏播放诊断日志（`adb logcat -s UvUDiag`）：
 * - 严格受 `Log.isLoggable("UvUDiag", Log.DEBUG)` 门控：普通用户 Release 包默认 `false`（零日志、零心跳、零性能开销）；
 * - 真机验收时通过 `adb shell setprop log.tag.UvUDiag DEBUG` 免重编实时开启，R8 Release 包同样有效；
 * - **绝对脱敏红线**：严禁输出任何 URL、IP、主机名、账号密码、文件路径或媒体标题，仅输出纯技术枚举与数值指标。
 */
internal object PlaybackDiagLog {
    private const val TAG = "UvUDiag"

    fun isEnabled(): Boolean = try {
        Log.isLoggable(TAG, Log.DEBUG)
    } catch (_: Throwable) {
        false
    }

    fun route(
        engine: PlaybackEngineKind,
        mpvProfile: MpvLaunchProfile?,
        container: String,
        hdr: String,
        reasonCode: String,
    ) {
        if (!isEnabled()) return
        val eng = engine.name.lowercase(Locale.US)
        val prof = if (engine == PlaybackEngineKind.MPV && mpvProfile != null) {
            " profile=${mpvProfile.name.lowercase(Locale.US)}"
        } else {
            ""
        }
        emit("ROUTE engine=$eng$prof container=${sanitizeToken(container)} hdr=${sanitizeToken(hdr)} reason=${sanitizeToken(reasonCode)}")
    }

    fun decoder(event: DecoderDiagEvent) {
        if (!isEnabled()) return
        val eng = event.engine.name.lowercase(Locale.US)
        val vDec = sanitizeToken(event.videoDecoder ?: event.videoCodec ?: "unknown")
        val mode = if (event.isHw) "hw" else "sw"
        val aCodec = sanitizeToken(event.audioCodec ?: "none")
        val fpsStr = if (event.fps > 0.0) String.format(Locale.US, "%.2f", event.fps) else "0"
        emit("DECODER engine=$eng video=$vDec($mode) audio=${sanitizeToken(event.audioMode)}($aCodec) res=${event.width}x${event.height}@$fpsStr hdr=${sanitizeToken(event.hdr)}")
    }

    fun subtitle(
        mode: String,
        surface: String,
        fonts: Int,
        hdrDim: Float,
    ) {
        if (!isEnabled()) return
        val dimStr = String.format(Locale.US, "%.2f", hdrDim)
        emit("SUB engine=${sanitizeToken(mode)} surface=${sanitizeToken(surface)} fonts=$fonts hdr_dim=$dimStr")
    }

    fun fallback(
        from: PlaybackEngineKind,
        to: PlaybackEngineKind,
        stage: String,
        profile: MpvLaunchProfile? = null,
    ) {
        if (!isEnabled()) return
        val profilePart = profile?.let { " profile=${it.name.lowercase(Locale.US)}" }.orEmpty()
        emit(
            "FALLBACK from=${from.name.lowercase(Locale.US)} to=${to.name.lowercase(Locale.US)} " +
                "stage=${sanitizeToken(stage)}$profilePart",
        )
    }

    fun health(
        engine: PlaybackEngineKind,
        posMs: Long,
        dropped: Int,
        bufMs: Long,
    ) {
        if (!isEnabled()) return
        emit("HEALTH engine=${engine.name.lowercase(Locale.US)} pos_ms=$posMs dropped=$dropped buf_ms=$bufMs")
    }

    fun sibling(
        stage: String,
        result: String,
        hits: Int = 0,
        code: Int = 0,
    ) {
        if (!isEnabled()) return
        emit("SIBLING stage=${sanitizeToken(stage)} result=${sanitizeToken(result)} hits=$hits code=$code")
    }

    private fun emit(line: String) {
        // 仍以 Log.isLoggable(TAG, Log.DEBUG) 作为默认静默门控（普通 Release 默认 false），
        // 开启后以 INFO 输出，绕过部分 Android TV 厂商（如 TCL Android 11）logd 全局丢弃三方 DEBUG 日志的策略。
        // Pure JVM unit test environment without Android Log implementation falls back silently.
        runCatching { Log.i(TAG, line) }
    }

    private fun sanitizeToken(raw: String): String =
        raw.trim().replace(Regex("""[^A-Za-z0-9._:/+-]"""), "_").take(64).ifEmpty { "none" }
}
