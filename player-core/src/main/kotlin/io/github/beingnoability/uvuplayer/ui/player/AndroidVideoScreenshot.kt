package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.platform.publishAndroidImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

internal suspend fun captureAndroidVideoScreenshot(
    context: Context,
    surfaceView: SurfaceView,
    isConstrainedMemory: Boolean = false,
): String =
    withContext(Dispatchers.IO) {
        val cacheDirectory = File(context.cacheDir, "video-screenshots").apply {
            check(exists() || mkdirs()) {
                context.localizedStringOrFallback(
                    R.string.player_err_screenshot_cache_dir,
                    "Failed to create screenshot cache directory",
                )
            }
        }
        val displayName = screenshotDisplayName()
        val temporary = File(cacheDirectory, ".part_$displayName")
        if (temporary.exists() && !temporary.delete()) {
            error(
                context.localizedStringOrFallback(
                    R.string.player_err_screenshot_clear_cache,
                    "Failed to clean up previous screenshot cache",
                ),
            )
        }

        try {
            val bitmap = copyVideoSurface(
                context = context,
                surfaceView = surfaceView,
                maxPixels = if (isConstrainedMemory) MAX_FALLBACK_PIXELS else 3840L * 2160L,
            )
            try {
                temporary.outputStream().buffered().use { output ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                        context.localizedStringOrFallback(
                            R.string.player_err_screenshot_encode,
                            "Failed to encode video screenshot",
                        )
                    }
                }
            } finally {
                bitmap.recycle()
            }
            check(temporary.length() > 0L) {
                context.localizedStringOrFallback(
                    R.string.player_err_screenshot_empty,
                    "Video screenshot is empty",
                )
            }
            publishAndroidImage(context, displayName, "image/png") { temporary.inputStream() }
        } finally {
            temporary.delete()
        }
    }

private suspend fun copyVideoSurface(context: Context, surfaceView: SurfaceView, maxPixels: Long): Bitmap {
    val dimensions = withContext(Dispatchers.Main.immediate) {
        check(surfaceView.isAttachedToWindow && surfaceView.holder.surface.isValid) {
            context.localizedStringOrFallback(
                R.string.player_err_screenshot_surface_detached,
                "Video surface is not attached",
            )
        }
        val width = surfaceView.width
        val height = surfaceView.height
        check(width > 0 && height > 0) {
            context.localizedStringOrFallback(
                R.string.player_err_screenshot_invalid_size,
                "Invalid video frame dimensions",
            )
        }
        val pixels = width.toLong() * height.toLong()
        if (pixels > maxPixels && maxPixels > 0L) {
            val scale = kotlin.math.sqrt(maxPixels.toDouble() / pixels.toDouble())
            (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
        } else {
            width to height
        }
    }
    val bitmap = withContext(Dispatchers.IO) {
        Bitmap.createBitmap(dimensions.first, dimensions.second, Bitmap.Config.ARGB_8888)
    }
    var lastResult = PixelCopy.ERROR_UNKNOWN
    var copied = false
    try {
        for (attempt in 0 until 3) {
            // PixelCopy 没有取消 API；必须在主线程复检 Surface 有效性并提交请求，同时捕获同步 IllegalArgumentException。
            lastResult = withContext(NonCancellable + Dispatchers.Main.immediate) {
                if (!surfaceView.isAttachedToWindow || !surfaceView.holder.surface.isValid) {
                    PixelCopy.ERROR_SOURCE_INVALID
                } else {
                    requestPixelCopyOnMain(surfaceView, bitmap)
                }
            }
            if (lastResult == PixelCopy.SUCCESS) {
                copied = true
                return bitmap
            }
            if (lastResult != PixelCopy.ERROR_SOURCE_NO_DATA || attempt == 2) break
            delay(80)
        }
        error(pixelCopyFailureMessage(context, lastResult))
    } finally {
        if (!copied) bitmap.recycle()
    }
}

private suspend fun requestPixelCopyOnMain(surfaceView: SurfaceView, bitmap: Bitmap): Int =
    suspendCancellableCoroutine { continuation ->
        try {
            PixelCopy.request(
                surfaceView,
                bitmap,
                { result -> if (continuation.isActive) continuation.resume(result) },
                Handler(Looper.getMainLooper()),
            )
        } catch (_: IllegalArgumentException) {
            if (continuation.isActive) continuation.resume(PixelCopy.ERROR_SOURCE_INVALID)
        }
    }

private fun pixelCopyFailureMessage(context: Context, result: Int): String = when (result) {
    PixelCopy.ERROR_SOURCE_NO_DATA -> context.localizedStringOrFallback(
        R.string.player_err_pixelcopy_no_data,
        "No video frame available to capture yet",
    )
    PixelCopy.ERROR_SOURCE_INVALID -> context.localizedStringOrFallback(
        R.string.player_err_pixelcopy_invalid_source,
        "Video surface is no longer valid",
    )
    PixelCopy.ERROR_DESTINATION_INVALID -> context.localizedStringOrFallback(
        R.string.player_err_pixelcopy_invalid_dest,
        "Invalid screenshot buffer",
    )
    PixelCopy.ERROR_TIMEOUT -> context.localizedStringOrFallback(
        R.string.player_err_pixelcopy_timeout,
        "Timed out capturing video frame",
    )
    else -> context.localizedStringOrFallback(
        R.string.player_err_pixelcopy_failed,
        "Failed to capture video frame (code $result)",
        result,
    )
}

private fun screenshotDisplayName(): String {
    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
    return "UvU_Player_$timestamp.png"
}

internal const val THUMBNAIL_MAX_WIDTH_PX = 480
private const val MAX_FALLBACK_PIXELS = 1280L * 720L // 严禁在 4K Surface 上分配 33MB 全尺寸回退 Bitmap
internal const val THUMBNAIL_MIN_INTERVAL_MS = 12_000L
private const val THUMBNAIL_FORCE_MIN_GAP_MS = 1_500L
private const val THUMBNAIL_POSITION_JUMP_MS = 15_000L

internal fun computeThumbnailDimensions(
    srcWidth: Int,
    srcHeight: Int,
    maxWidthPx: Int = THUMBNAIL_MAX_WIDTH_PX,
): Pair<Int, Int> {
    require(srcWidth > 0 && srcHeight > 0 && maxWidthPx > 0)
    if (srcWidth <= maxWidthPx) return srcWidth to srcHeight
    val dstHeight = ((srcHeight.toLong() * maxWidthPx) / srcWidth).toInt().coerceAtLeast(1)
    return maxWidthPx to dstHeight
}

/**
 * 缩略图抓帧防抖与单飞门控（纯 Kotlin，支持 JVM 单测）：
 * - 同一时刻仅允许 1 个 `PixelCopy` 在途（单飞）；
 * - 常规触发保持 12s 冷却，新剧集切换立即放行；
 * - 切集 / 退出 / 大跨度 Seek（>=15s 且距上次 >=1.5s）允许及时刷新以准确反映当前观看帧。
 */
internal class ThumbnailCaptureGate(
    private val minIntervalMs: Long = THUMBNAIL_MIN_INTERVAL_MS,
) {
    private var inFlight = false
    private var lastMediaKey: String? = null
    private var lastCaptureAtMs: Long = 0L
    private var lastPositionMs: Long = Long.MIN_VALUE

    fun tryAcquire(
        mediaKey: String,
        positionMs: Long,
        nowMs: Long,
        force: Boolean = false,
    ): Boolean {
        if (mediaKey.isBlank() || inFlight) return false
        val sameMedia = mediaKey == lastMediaKey
        if (sameMedia) {
            val elapsed = nowMs - lastCaptureAtMs
            val jumpedFar = lastPositionMs != Long.MIN_VALUE &&
                kotlin.math.abs(positionMs - lastPositionMs) >= THUMBNAIL_POSITION_JUMP_MS
            val allowed = when {
                elapsed >= minIntervalMs -> true
                (force || jumpedFar) && elapsed >= THUMBNAIL_FORCE_MIN_GAP_MS -> true
                else -> false
            }
            if (!allowed) return false
        }
        inFlight = true
        return true
    }

    fun onFinished(mediaKey: String, positionMs: Long, nowMs: Long, succeeded: Boolean) {
        inFlight = false
        if (succeeded) {
            lastMediaKey = mediaKey
            lastCaptureAtMs = nowMs
            lastPositionMs = positionMs
        }
    }

    fun hasCaptured(mediaKey: String): Boolean = lastMediaKey == mediaKey && lastCaptureAtMs > 0L
}

/**
 * 安全非阻塞 `PixelCopy` 缩略图抓取（主线程调用）：
 * - 主线程校验 `SurfaceView` 附着与尺寸有效后创建 <=480px 目标小图；
 * - `PixelCopy.request` 整体包裹于 `try/catch (Throwable)`（同步抛错立即回收）；
 * - 提交成功后由回调独占 `Bitmap` 生命周期：成功移交 [onCaptured]，失败立即回收，
 *   绝不在可取消协程 `finally` 中回收在途 `Bitmap`（杜绝 `libhwui` UAF）。
 */
internal fun requestVideoThumbnailFrame(
    surfaceView: SurfaceView,
    maxWidthPx: Int = THUMBNAIL_MAX_WIDTH_PX,
    onCaptured: (Bitmap) -> Unit,
    onFinished: (Boolean) -> Unit = {},
): Boolean {
    if (Looper.myLooper() != Looper.getMainLooper()) return false
    if (!surfaceView.isAttachedToWindow) return false
    val surface = surfaceView.holder?.surface ?: return false
    if (!surface.isValid) return false
    val srcWidth = surfaceView.width
    val srcHeight = surfaceView.height
    if (srcWidth <= 0 || srcHeight <= 0) return false

    val (dstW, dstH) = computeThumbnailDimensions(srcWidth, srcHeight, maxWidthPx)
    val handler = Handler(Looper.getMainLooper())

    fun submitCopy(targetW: Int, targetH: Int, attempt: Int, isFallbackFullSize: Boolean): Boolean {
        if (!surfaceView.isAttachedToWindow || surfaceView.holder?.surface?.isValid != true) return false
        val bitmap = runCatching {
            Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return false
        return try {
            PixelCopy.request(
                surfaceView,
                bitmap,
                { copyResult ->
                    if (copyResult == PixelCopy.SUCCESS) {
                        onCaptured(bitmap)
                        onFinished(true)
                    } else {
                        runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
                        Log.w("UvUThumb", "PixelCopy fail=$copyResult ${targetW}x${targetH} src=${srcWidth}x${srcHeight} fallback=$isFallbackFullSize attempt=$attempt")
                        when {
                            copyResult == PixelCopy.ERROR_SOURCE_NO_DATA && attempt < 2 &&
                                surfaceView.isAttachedToWindow && surfaceView.holder?.surface?.isValid == true -> {
                                handler.postDelayed({
                                    if (!submitCopy(targetW, targetH, attempt + 1, isFallbackFullSize)) {
                                        onFinished(false)
                                    }
                                }, 150L)
                            }
                            !isFallbackFullSize && (targetW != srcWidth || targetH != srcHeight) &&
                                srcWidth.toLong() * srcHeight.toLong() <= MAX_FALLBACK_PIXELS &&
                                surfaceView.isAttachedToWindow && surfaceView.holder?.surface?.isValid == true -> {
                                if (!submitCopy(srcWidth, srcHeight, 0, isFallbackFullSize = true)) {
                                    onFinished(false)
                                }
                            }
                            else -> onFinished(false)
                        }
                    }
                },
                handler,
            )
            true
        } catch (t: Throwable) {
            Log.w("UvUThumb", "PixelCopy threw", t)
            runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
            false
        }
    }

    val ok = submitCopy(dstW, dstH, attempt = 0, isFallbackFullSize = false)
    if (!ok) onFinished(false)
    return ok
}
