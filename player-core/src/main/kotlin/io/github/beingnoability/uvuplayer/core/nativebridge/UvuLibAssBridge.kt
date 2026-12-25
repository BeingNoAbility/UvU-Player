package io.github.beingnoability.uvuplayer.core.nativebridge

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.nio.ByteBuffer

data class AssFrameGeometry(
    val frameW: Int,
    val frameH: Int,
    val storageW: Int,
    val storageH: Int,
    val marginT: Int,
    val marginB: Int,
    val marginL: Int,
    val marginR: Int,
    val useMargins: Boolean,
    val par: Double,
)

internal data class AssStyleOverrideSpec(
    val mode: Int,
    val fontScale: Double,
    val fontName: String?,
    val fontSize: Double,
    val primaryColorAssRgba: Int,
    val outlineColorAssRgba: Int,
    val backColorAssRgba: Int,
    val bold: Boolean,
    val outline: Double,
    val shadow: Double,
    val borderStyle: Int,
    val marginV: Int,
    val linePosition: Double,
)

/**
 * 复用 `libmpv.so` 导出的 219 个 `libass` 符号的 JNI 桥：
 * - 生成持久化 `fonts.conf`（将 `<cachedir>` 重定向至应用可写 `cacheDir/fontconfig`，修复 `/var/local/cache/fontconfig` 不可写导致的 1–4s 起播扫描卡顿）；
 * - 支持脏区预乘 RGBA `Bitmap` 直写与 GLES `ALPHA_8` 纹理图集两种输出路径。
 */
internal object UvuLibAssBridge {
    const val RENDER_ERROR = -1
    const val RENDER_UNCHANGED = 0
    const val RENDER_RENDERED = 1
    const val RENDER_CLEARED = 2

    const val OVERRIDE_MODE_NO = 0
    const val OVERRIDE_MODE_SCALE = 1
    const val OVERRIDE_MODE_FORCE = 2

    fun isAvailable(): Boolean {
        if (!UvuNativeLoader.ensureLibAssLoaded()) return false
        return runCatching { nativeIsAvailable() }.getOrDefault(false)
    }

    /**
     * 在 `context.filesDir/fontconfig/fonts.conf` 生成持久化 Fontconfig 配置文件，
     * 返回绝对路径供 `ass_set_fonts()` 使用。
     */
    fun ensureFontConfigFile(
        context: Context,
        extraFontDirs: List<File> = emptyList(),
    ): File {
        val cfgDir = File(context.filesDir, "fontconfig").apply { mkdirs() }
        val cacheDir = File(context.cacheDir, "fontconfig").apply { mkdirs() }
        val subtitleFontsDir = File(context.filesDir, "subtitle_fonts").apply { mkdirs() }

        val scanDirs = buildList {
            add(subtitleFontsDir.absolutePath)
            extraFontDirs.forEach { dir ->
                if (dir.exists() && dir.isDirectory) add(dir.absolutePath)
            }
            listOf("/system/fonts", "/product/fonts", "/system_ext/fonts").forEach { sysDir ->
                if (File(sysDir).isDirectory) add(sysDir)
            }
        }.distinct()

        val xml = buildFontConfigXml(
            cacheDirPath = cacheDir.absolutePath,
            fontDirPaths = scanDirs,
        )
        val cfgFile = File(cfgDir, "fonts.conf")
        val existing = runCatching { if (cfgFile.isFile) cfgFile.readText(Charsets.UTF_8) else null }.getOrNull()
        if (existing != xml) {
            val tmpFile = File(cfgDir, "fonts.conf.tmp.${System.nanoTime()}")
            tmpFile.writeText(xml, Charsets.UTF_8)
            if (!tmpFile.renameTo(cfgFile)) {
                cfgFile.writeText(xml, Charsets.UTF_8)
                tmpFile.delete()
            }
        }
        return cfgFile
    }

    /**
     * 查找系统默认 CJK 兜底字体路径（供无 Fontconfig 命中时立即渲染中文/日文字幕）：
     * 优先命中经典路径，缺失时动态扫描 `/system/fonts`、`/product/fonts`、`/system_ext/fonts` 适配 Android 15–17 OEM 变体。
     */
    fun findDefaultFallbackFontPath(): String? {
        val fastCandidates = listOf(
            "/system/fonts/NotoSansCJK-Regular.ttc",
            "/system/fonts/NotoSerifCJK-Regular.ttc",
            "/product/fonts/NotoSansCJK-Regular.ttc",
            "/system_ext/fonts/NotoSansCJK-Regular.ttc",
            "/system/fonts/DroidSansFallback.ttf",
        )
        fastCandidates.firstOrNull { File(it).isFile }?.let { return it }

        val scanDirs = listOf("/system/fonts", "/product/fonts", "/system_ext/fonts")
        val allFontFiles = scanDirs.flatMap { dirPath ->
            runCatching {
                File(dirPath).listFiles()?.filter { it.isFile }?.toList().orEmpty()
            }.getOrDefault(emptyList())
        }
        selectBestFallbackFontPath(allFontFiles.map { it.absolutePath })?.let { return it }
        return listOf("/system/fonts/Roboto-Regular.ttf", "/system/fonts/DroidSans.ttf")
            .firstOrNull { File(it).isFile }
    }

    /** 纯函数：从系统字体路径列表中优先选出 Regular 权重的 CJK 字体，其次通用兜底字体。 */
    internal fun selectBestFallbackFontPath(fontPaths: List<String>): String? {
        val validExts = setOf("ttc", "ttf", "otf")
        val scored = fontPaths.mapNotNull { path ->
            val fileName = path.substringAfterLast('/')
            val ext = fileName.substringAfterLast('.', "").lowercase()
            if (ext !in validExts) return@mapNotNull null
            val lower = fileName.lowercase()
            var score = 0
            if ("cjk" in lower || "hans" in lower || "chinese" in lower || "sourcehan" in lower) score += 100
            if (Regex("""(^|[_\-])(sc|chs|cn|zh)([_\-.]|$)""").containsMatchIn(lower)) score += 90
            if ("misans" in lower || "harmony" in lower || "pingfang" in lower || "heiti" in lower || "songti" in lower || "oppocjk" in lower || "oneplussans" in lower) {
                score += 80
            }
            if ("fallback" in lower) score += 60
            if ("noto" in lower && ("sans" in lower || "serif" in lower)) score += 20
            if (score == 0) return@mapNotNull null
            if ("regular" in lower || "normal" in lower) score += 15
            if ("bold" in lower || "black" in lower || "heavy" in lower || "thin" in lower || "light" in lower || "italic" in lower) {
                score -= 10
            }
            if ("mono" in lower || "emoji" in lower || "symbol" in lower) score -= 80
            if (score <= 0) return@mapNotNull null
            path to score
        }
        return scored.maxByOrNull { it.second }?.first
    }

    internal fun buildFontConfigXml(
        cacheDirPath: String,
        fontDirPaths: List<String>,
    ): String = buildString {
        appendLine("""<?xml version="1.0"?>""")
        appendLine("""<!DOCTYPE fontconfig SYSTEM "fonts.dtd">""")
        appendLine("<fontconfig>")
        fontDirPaths.forEach { dir ->
            append("  <dir>").append(escapeXml(dir)).appendLine("</dir>")
        }
        append("  <cachedir>").append(escapeXml(cacheDirPath)).appendLine("</cachedir>")
        appendLine("</fontconfig>")
    }

    private fun escapeXml(raw: String): String = raw
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    fun create(
        fontsDir: String?,
        fontConfigPath: String?,
        defaultFontPath: String?,
        defaultFontFamily: String?,
        glyphCacheMax: Int,
        bitmapCacheMb: Int,
    ): Long {
        if (!isAvailable()) return 0L
        return nativeCreate(
            fontsDir = fontsDir,
            fontConfigPath = fontConfigPath,
            defaultFontPath = defaultFontPath,
            defaultFontFamily = defaultFontFamily,
            glyphCacheMax = glyphCacheMax,
            bitmapCacheMb = bitmapCacheMb,
        )
    }

    fun reloadFonts(
        handle: Long,
        fontConfigPath: String?,
        defaultFontPath: String?,
        defaultFontFamily: String?,
    ) {
        if (handle != 0L) nativeReloadFonts(handle, fontConfigPath, defaultFontPath, defaultFontFamily)
    }

    fun addFont(handle: Long, name: String, data: ByteArray) {
        if (handle != 0L && name.isNotBlank() && data.isNotEmpty()) nativeAddFont(handle, name, data)
    }

    fun clearFonts(handle: Long) {
        if (handle != 0L) nativeClearFonts(handle)
    }

    fun setFrameGeometry(handle: Long, geometry: AssFrameGeometry) {
        if (handle != 0L) {
            nativeSetFrameGeometry(
                handle,
                geometry.frameW,
                geometry.frameH,
                geometry.storageW,
                geometry.storageH,
                geometry.marginT,
                geometry.marginB,
                geometry.marginL,
                geometry.marginR,
                geometry.useMargins,
                geometry.par,
            )
        }
    }

    fun setStyleOverride(handle: Long, style: AssStyleOverrideSpec) {
        if (handle != 0L) {
            nativeSetStyleOverride(
                handle,
                style.mode,
                style.fontScale,
                style.fontName,
                style.fontSize,
                style.primaryColorAssRgba,
                style.outlineColorAssRgba,
                style.backColorAssRgba,
                style.bold,
                style.outline,
                style.shadow,
                style.borderStyle,
                style.marginV,
                style.linePosition,
            )
        }
    }

    fun setSecondaryStyleOverride(handle: Long, style: AssStyleOverrideSpec) {
        if (handle != 0L) {
            nativeSetSecondaryStyleOverride(
                handle,
                style.mode,
                style.fontScale,
                style.fontName,
                style.fontSize,
                style.primaryColorAssRgba,
                style.outlineColorAssRgba,
                style.backColorAssRgba,
                style.bold,
                style.outline,
                style.shadow,
                style.borderStyle,
                style.marginV,
                style.linePosition,
            )
        }
    }

    fun openStreamingTrack(handle: Long, codecPrivate: ByteArray, pruneDelayMs: Long = 60_000L): Boolean =
        handle != 0L && nativeOpenStreamingTrack(handle, codecPrivate, pruneDelayMs)

    fun configurePrune(handle: Long, pruneDelayMs: Long) {
        if (handle != 0L && pruneDelayMs >= 0L) nativeConfigurePrune(handle, pruneDelayMs)
    }

    fun processChunk(handle: Long, chunk: ByteArray, startMs: Long, durationMs: Long) {
        if (handle != 0L && chunk.isNotEmpty()) nativeProcessChunk(handle, chunk, startMs, durationMs)
    }

    fun openMemoryTrack(handle: Long, scriptUtf8: ByteArray): Boolean =
        handle != 0L && scriptUtf8.isNotEmpty() && nativeOpenMemoryTrack(handle, scriptUtf8)

    fun openSecondaryMemoryTrack(handle: Long, scriptUtf8: ByteArray): Boolean =
        handle != 0L && scriptUtf8.isNotEmpty() && nativeOpenSecondaryMemoryTrack(handle, scriptUtf8)

    fun flushEvents(handle: Long) {
        if (handle != 0L) nativeFlushEvents(handle)
    }

    fun clearTrack(handle: Long) {
        if (handle != 0L) nativeClearTrack(handle)
    }

    fun clearSecondaryTrack(handle: Long) {
        if (handle != 0L) nativeClearSecondaryTrack(handle)
    }

    fun renderToBitmap(
        handle: Long,
        timeMs: Long,
        bitmap: Bitmap,
        hdrDimmer: Float,
        outDirtyRect: IntArray?,
        renderPrimary: Boolean = true,
    ): Int = if (handle != 0L) {
        nativeRenderToBitmap(handle, timeMs, bitmap, hdrDimmer, outDirtyRect, renderPrimary)
    } else {
        RENDER_UNCHANGED
    }

    fun prepareGlAtlas(
        handle: Long,
        timeMs: Long,
        hdrDimmer: Float,
        outMeta: IntArray,
        renderPrimary: Boolean = true,
    ): Int = if (handle != 0L) {
        nativePrepareGlAtlas(handle, timeMs, hdrDimmer, outMeta, renderPrimary)
    } else {
        RENDER_UNCHANGED
    }

    fun copyGlAtlas(
        handle: Long,
        outQuads: IntArray,
        dstAtlasBuffer: ByteBuffer,
    ): Boolean = handle != 0L && nativeCopyGlAtlas(handle, outQuads, dstAtlasBuffer)

    fun drainLogs(handle: Long): Array<String>? {
        if (handle == 0L) return null
        val raw = nativeDrainLogs(handle) ?: return null
        return Array(raw.size) { i ->
            val bytes = raw[i]
            if (bytes != null) String(bytes, Charsets.UTF_8) else ""
        }
    }

    fun destroy(handle: Long) {
        if (handle != 0L) nativeDestroy(handle)
    }

    /** 将 Android ARGB (`0xAARRGGBB`) 转为 libass `ASS_Style` 颜色格式 (`0xRRGGBBAA`，其中 AA=0x00 不透明、0xFF 全透明)。 */
    internal fun argbToLibAssColor(argb: Int): Int {
        val a = (argb ushr 24) and 0xFF
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        val invA = 255 - a
        return (r shl 24) or (g shl 16) or (b shl 8) or invA
    }

    @JvmStatic private external fun nativeIsAvailable(): Boolean
    @JvmStatic private external fun nativeCreate(
        fontsDir: String?,
        fontConfigPath: String?,
        defaultFontPath: String?,
        defaultFontFamily: String?,
        glyphCacheMax: Int,
        bitmapCacheMb: Int,
    ): Long
    @JvmStatic private external fun nativeReloadFonts(
        handle: Long,
        fontConfigPath: String?,
        defaultFontPath: String?,
        defaultFontFamily: String?,
    )
    @JvmStatic private external fun nativeAddFont(handle: Long, name: String, data: ByteArray)
    @JvmStatic private external fun nativeClearFonts(handle: Long)
    @JvmStatic private external fun nativeSetFrameGeometry(
        handle: Long,
        frameW: Int,
        frameH: Int,
        storageW: Int,
        storageH: Int,
        marginT: Int,
        marginB: Int,
        marginL: Int,
        marginR: Int,
        useMargins: Boolean,
        par: Double,
    )
    @JvmStatic private external fun nativeSetStyleOverride(
        handle: Long,
        mode: Int,
        fontScale: Double,
        fontName: String?,
        fontSize: Double,
        primaryColorRgba: Int,
        outlineColorRgba: Int,
        backColorRgba: Int,
        bold: Boolean,
        outline: Double,
        shadow: Double,
        borderStyle: Int,
        marginV: Int,
        linePosition: Double,
    )
    @JvmStatic private external fun nativeSetSecondaryStyleOverride(
        handle: Long,
        mode: Int,
        fontScale: Double,
        fontName: String?,
        fontSize: Double,
        primaryColorRgba: Int,
        outlineColorRgba: Int,
        backColorRgba: Int,
        bold: Boolean,
        outline: Double,
        shadow: Double,
        borderStyle: Int,
        marginV: Int,
        linePosition: Double,
    )
    @JvmStatic private external fun nativeOpenStreamingTrack(
        handle: Long,
        codecPrivate: ByteArray,
        pruneDelayMs: Long,
    ): Boolean
    @JvmStatic private external fun nativeConfigurePrune(handle: Long, pruneDelayMs: Long)
    @JvmStatic private external fun nativeProcessChunk(
        handle: Long,
        chunk: ByteArray,
        startMs: Long,
        durationMs: Long,
    )
    @JvmStatic private external fun nativeOpenMemoryTrack(handle: Long, scriptUtf8: ByteArray): Boolean
    @JvmStatic private external fun nativeOpenSecondaryMemoryTrack(handle: Long, scriptUtf8: ByteArray): Boolean
    @JvmStatic private external fun nativeFlushEvents(handle: Long)
    @JvmStatic private external fun nativeClearTrack(handle: Long)
    @JvmStatic private external fun nativeClearSecondaryTrack(handle: Long)
    @JvmStatic private external fun nativeRenderToBitmap(
        handle: Long,
        timeMs: Long,
        bitmap: Bitmap,
        hdrDimmer: Float,
        outDirtyRect: IntArray?,
        renderPrimary: Boolean,
    ): Int
    @JvmStatic private external fun nativePrepareGlAtlas(
        handle: Long,
        timeMs: Long,
        hdrDimmer: Float,
        outMeta: IntArray,
        renderPrimary: Boolean,
    ): Int
    @JvmStatic private external fun nativeCopyGlAtlas(
        handle: Long,
        outQuads: IntArray,
        dstAtlasBuffer: ByteBuffer,
    ): Boolean
    @JvmStatic private external fun nativeDrainLogs(handle: Long): Array<ByteArray?>?
    @JvmStatic private external fun nativeDestroy(handle: Long)
}
