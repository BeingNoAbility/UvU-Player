package io.github.beingnoability.uvuplayer.core.subtitle

import android.content.Context
import android.graphics.Bitmap
import io.github.beingnoability.uvuplayer.core.nativebridge.AssFrameGeometry
import io.github.beingnoability.uvuplayer.core.nativebridge.UvuLibAssBridge
import io.github.beingnoability.uvuplayer.core.player.ExternalSubtitleSource
import io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig
import io.github.beingnoability.uvuplayer.core.player.TrackInfo
import io.github.beingnoability.uvuplayer.core.player.TrackType
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.LogLevel
import io.github.beingnoability.uvuplayer.platform.SystemFonts
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs

internal enum class ActiveSubtitleMode {
    NONE,
    LIBASS,
    PGS,
    VOBSUB,
    TEXT_CUES,
}

/**
 * 独立于视频管线的多格式字幕引擎（供 `Media3PlayerEngine` 与 `SubtitleOverlayView` 共享）：
 * - 惰性初始化 `UvuLibAssBridge`（仅当激活 ASS/SSA/SRT/VTT 时才加载 `libmpv.so` 内的 `libass`）；
 * - 统一管理内封流式字幕（来自 `UvuSubtitleRenderer`）与外挂合成字幕轨（`id >= EXTERNAL_TRACK_ID_BASE`，切换零视频重载）；
 * - 严格在内部以 `ReentrantLock` 保护 `assHandle`/`externalTracks`/`mediaGeneration`，渲染线程仅走非阻塞 `tryLock()`。
 */
internal class SubtitleEngine(
    private val context: Context,
    private val isConstrainedMemory: Boolean,
    private val appLogger: AppLogger? = null,
) : AutoCloseable {

    companion object {
        const val EXTERNAL_TRACK_ID_BASE = 10_000
        const val RENDER_LOCK_BUSY = -100
        private const val ASS_FLUSH_SEEK_THRESHOLD_MS = 60_000L

        internal fun computeAssPruneDelayMs(subtitleDelayMs: Long): Long = io.github.beingnoability.uvuplayer.core.subtitle.computeAssPruneDelayMs(subtitleDelayMs)
        internal fun subPosToLibAssLinePosition(subPos: Int): Double = io.github.beingnoability.uvuplayer.core.subtitle.subPosToLibAssLinePosition(subPos)
        internal fun parseTx3gSample(data: ByteArray, length: Int): String? = io.github.beingnoability.uvuplayer.core.subtitle.parseTx3gSample(data, length)
        internal fun resolveSourceExtension(source: ExternalSubtitleSource): String = io.github.beingnoability.uvuplayer.core.subtitle.resolveSourceExtension(source)
        internal fun parseMatroskaAssSample(rawBytes: ByteArray, fallbackStartMs: Long): ParsedMatroskaAssSample? = io.github.beingnoability.uvuplayer.core.subtitle.parseMatroskaAssSample(rawBytes, fallbackStartMs)
        internal fun parseAssTimestampMs(ts: String): Long? = io.github.beingnoability.uvuplayer.core.subtitle.parseAssTimestampMs(ts)
        internal fun parseMatroskaSrtSample(rawText: String): ParsedMatroskaSrtSample? = io.github.beingnoability.uvuplayer.core.subtitle.parseMatroskaSrtSample(rawText)
    }

    private val lock = ReentrantLock()
    private val mediaGeneration = AtomicLong(0L)
    private val nextExternalTrackId = AtomicInteger(EXTERNAL_TRACK_ID_BASE)
    private val externalTracks = LinkedHashMap<Int, ExternalSubtitleTrackEntry>()

    fun currentMediaGeneration(): Long = mediaGeneration.get()

    @Volatile private var selectedExternalTrackId: Int? = null
    @Volatile private var subtitleEnabled: Boolean = true
    @Volatile private var secondaryAssActive: Boolean = false
    @Volatile private var subtitleDelayMs: Long = 0L
    @Volatile private var styleConfig: SubtitleStyleConfig = SubtitleStyleConfig()
    @Volatile private var hdrDimmer: Float = 1.0f
    @Volatile private var activeModeSnapshot: ActiveSubtitleMode = ActiveSubtitleMode.NONE
    @Volatile private var fallbackCueLines: List<String> = emptyList()
    @Volatile private var cachedEmbeddedFontCount: Int = 0

    private var assHandle: Long = 0L
    private var fontConfigPath: String? = null
    private var defaultFontPath: String? = null
    // 仅在 libass 尚未初始化前暂存内嵌字体字节，注入 Native 后立刻释放，避免 32-bit TV Java+Native 双倍驻留
    private val pendingEmbeddedFonts = LinkedHashMap<String, ByteArray>()
    private val embeddedFontNames = LinkedHashSet<String>()

    private var activeMode: ActiveSubtitleMode = ActiveSubtitleMode.NONE
    private var isConvertedPlainText: Boolean = false
    private var embeddedCodecMime: String? = null
    private var lastAssPositionMs: Long = Long.MIN_VALUE

    private val pgsRenderer = StreamingPgsRenderer()
    private val vobsubRenderer = VobsubSubtitleRenderer()

    // 专职后台线程执行外挂 .sup / .sub 流式预读与二分 Seek，彻底杜绝主线程 NetworkOnMainThreadException 与锁竞争
    private val externalIoExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "uvu-sub-io").apply { isDaemon = true }
    }
    private val externalIoGen = AtomicLong(0L)
    private val externalSelectionGen = AtomicLong(0L)
    private val secondarySelectionGen = AtomicLong(0L)
    private val scheduledPrefetchGen = AtomicLong(-1L)
    private val latestPrefetchPtsMs = AtomicLong(0L)
    @Volatile private var externalSeekPending = false

    private var frameGeometry: AssFrameGeometry? = null

    private val _contentVersion = MutableStateFlow(0L)
    val contentVersion: StateFlow<Long> = _contentVersion.asStateFlow()

    val hasSecondaryAss: Boolean get() = secondaryAssActive
    val currentMode: ActiveSubtitleMode get() = if (subtitleEnabled) activeModeSnapshot else ActiveSubtitleMode.NONE
    val currentDelayMs: Long get() = subtitleDelayMs
    val currentHdrDimmer: Float get() = hdrDimmer
    val activeExternalTrackId: Int? get() = selectedExternalTrackId
    val embeddedFontCount: Int get() = cachedEmbeddedFontCount
    val currentStyleConfig: SubtitleStyleConfig get() = styleConfig

    fun currentFallbackCueLines(): List<String> = if (subtitleEnabled) fallbackCueLines else emptyList()

    /** 接收 Media3 兜底 TextRenderer 输出的纯文本 Cue（覆盖 `.mp4` `tx3g` / DVB / CEA-608/708）。 */
    fun onFallbackTextCues(lines: List<String>) {
        lock.withLock {
            if (selectedExternalTrackId != null) return
            if (activeMode != ActiveSubtitleMode.NONE && activeMode != ActiveSubtitleMode.TEXT_CUES) return
            if (lines.isEmpty() && fallbackCueLines.isEmpty()) return
            fallbackCueLines = lines
            if (lines.isNotEmpty()) setActiveModeLocked(ActiveSubtitleMode.TEXT_CUES)
            bumpContentVersionLocked()
        }
    }

    /** 列出已注册的外挂合成字幕轨（供 `Media3PlayerEngine` 与内封轨合并输出）。 */
    fun externalTrackInfos(): List<TrackInfo> = lock.withLock {
        externalTracks.values.map { entry ->
            TrackInfo(
                id = entry.trackId,
                type = TrackType.SUBTITLE,
                title = entry.displayTitle,
                lang = entry.vobsubLang,
                codec = entry.ext.ifBlank { "ext" },
                external = true,
                selected = subtitleEnabled && selectedExternalTrackId == entry.trackId,
            )
        }
    }

    /**
     * 注册外挂字幕并按需立即激活（零视频重载、200 MiB `.sup` 零落盘）。
     * 对包含多语言轨的外挂 VobSub `.idx`，自动展开全部 `IdxTrack` 为独立可选轨；
     * 若 `selectImmediately == true` 且打开失败，会回滚注册并返回 `null`，避免产生死轨或误关内封字幕。
     */
    fun addExternalSubtitle(
        source: ExternalSubtitleSource,
        selectImmediately: Boolean = true,
        expectedMediaGeneration: Long? = null,
    ): Int? {
        if (expectedMediaGeneration != null && mediaGeneration.get() != expectedMediaGeneration) return null
        val ext = resolveSourceExtension(source)
        val entriesToRegister = buildExternalSubtitleTrackEntries(source, ext) { nextExternalTrackId.getAndIncrement() }

        val registered = lock.withLock {
            if (expectedMediaGeneration != null && mediaGeneration.get() != expectedMediaGeneration) {
                false
            } else {
                entriesToRegister.forEach { entry -> externalTracks[entry.trackId] = entry }
                true
            }
        }
        if (!registered) return null
        val primaryEntry = entriesToRegister.first()
        if (selectImmediately && !selectExternalTrack(primaryEntry.trackId)) {
            lock.withLock {
                entriesToRegister.forEach { entry ->
                    if (externalTracks[entry.trackId] === entry) externalTracks.remove(entry.trackId)
                }
            }
            return null
        }
        return primaryEntry.trackId
    }

    /**
     * 设置或清除外挂文本副字幕（仅 `.srt` / `.vtt` / `.ass` / `.ssa`）：
     * 独立于主字幕 `ActiveSubtitleMode` 与切轨状态，仅在显式传 `null` 或 `resetForNewMedia()` 时释放。
     */
    fun setSecondarySubtitle(source: ExternalSubtitleSource?): Boolean {
        val gen = secondarySelectionGen.incrementAndGet()
        if (source == null) {
            lock.withLock {
                secondaryAssActive = false
                if (assHandle != 0L) UvuLibAssBridge.clearSecondaryTrack(assHandle)
                bumpContentVersionLocked()
            }
            return true
        }
        val prepared = prepareSecondarySubtitleScript(source, styleConfig, context) {
            secondarySelectionGen.get() == gen
        } ?: return false

        return lock.withLock {
            if (secondarySelectionGen.get() != gen) return@withLock false
            prepared.fontConfigPath?.let { fontConfigPath = it }
            val h = ensureAssHandleLocked() ?: return@withLock false
            if (!UvuLibAssBridge.openSecondaryMemoryTrack(h, prepared.scriptUtf8)) return@withLock false
            secondaryAssActive = true
            SubtitleStyleApplier.applySecondary(h, styleConfig)
            bumpContentVersionLocked()
            true
        }
    }

    /** 激活指定外挂字幕轨（同步切轨，不重启视频解码器；带代次守卫防止并发切集/切轨提交陈旧句柄）。 */
    fun selectExternalTrack(trackId: Int): Boolean {
        val selGen = externalSelectionGen.incrementAndGet()
        val entry = lock.withLock { externalTracks[trackId] } ?: return false
        return openExternalSource(entry, selGen)
    }

    /** 切回内封字幕（取消当前外挂轨）或彻底关闭字幕。 */
    fun selectEmbeddedOrOff(enabled: Boolean) {
        externalSelectionGen.incrementAndGet()
        externalIoGen.incrementAndGet()
        scheduledPrefetchGen.set(-1L)
        externalSeekPending = false
        lock.withLock {
            val wasExternal = selectedExternalTrackId != null
            selectedExternalTrackId = null
            subtitleEnabled = enabled
            if (!enabled) {
                fallbackCueLines = emptyList()
                if (wasExternal) {
                    pgsRenderer.close()
                    vobsubRenderer.close()
                    if (assHandle != 0L) UvuLibAssBridge.clearTrack(assHandle)
                }
                bumpContentVersionLocked()
            } else if (wasExternal) {
                pgsRenderer.close()
                vobsubRenderer.close()
                if (assHandle != 0L) UvuLibAssBridge.clearTrack(assHandle)
                fallbackCueLines = emptyList()
                isConvertedPlainText = false
                setActiveModeLocked(ActiveSubtitleMode.NONE)
                bumpContentVersionLocked()
            } else {
                forceAssRedrawLocked()
                bumpContentVersionLocked()
            }
        }
    }

    /** 清空单集状态（切集/加载新视频时调用，释放内嵌字体与轨道，保留原生 `libass` 上下文）。 */
    fun resetForNewMedia() {
        externalSelectionGen.incrementAndGet()
        secondarySelectionGen.incrementAndGet()
        externalIoGen.incrementAndGet()
        scheduledPrefetchGen.set(-1L)
        externalSeekPending = false
        subtitleDelayMs = 0L
        lock.withLock {
            mediaGeneration.incrementAndGet()
            externalTracks.clear()
            selectedExternalTrackId = null
            subtitleEnabled = true
            secondaryAssActive = false
            embeddedCodecMime = null
            isConvertedPlainText = false
            fallbackCueLines = emptyList()
            lastAssPositionMs = Long.MIN_VALUE
            setActiveModeLocked(ActiveSubtitleMode.NONE)
            pendingEmbeddedFonts.clear()
            embeddedFontNames.clear()
            cachedEmbeddedFontCount = 0
            pgsRenderer.close()
            vobsubRenderer.close()
            if (assHandle != 0L) {
                UvuLibAssBridge.clearTrack(assHandle)
                UvuLibAssBridge.clearSecondaryTrack(assHandle)
                UvuLibAssBridge.clearFonts(assHandle)
            }
            bumpContentVersionLocked()
        }
    }

    /** 注入 MKV 内嵌字体（异步调用）。 */
    fun addEmbeddedFont(name: String, bytes: ByteArray) {
        lock.withLock {
            embeddedFontNames.add(name)
            cachedEmbeddedFontCount = embeddedFontNames.size
            if (assHandle != 0L) {
                UvuLibAssBridge.addFont(assHandle, name, bytes)
            } else {
                pendingEmbeddedFonts[name] = bytes
            }
        }
    }

    /** 字体批次加载完毕后热刷新 `libass` 字体表（触发下一帧重绘）。 */
    fun reloadFonts() {
        val cfgPath = prewarmFontConfigPath(context, styleConfig)
        lock.withLock {
            if (cfgPath != null) fontConfigPath = cfgPath
            if (assHandle != 0L) {
                UvuLibAssBridge.reloadFonts(
                    handle = assHandle,
                    fontConfigPath = fontConfigPath,
                    defaultFontPath = defaultFontPath,
                    defaultFontFamily = styleConfig.font.takeIf { it.isNotBlank() } ?: "sans-serif",
                )
                bumpContentVersionLocked()
            }
        }
    }

    fun applyStyle(config: SubtitleStyleConfig) {
        val prev = styleConfig
        val fontChanged = prev.font != config.font || prev.fontDir != config.fontDir
        val updatedCfgPath = if (fontChanged) prewarmFontConfigPath(context, config) else null
        lock.withLock {
            styleConfig = config
            if (updatedCfgPath != null) fontConfigPath = updatedCfgPath
            if (assHandle != 0L) {
                if (fontChanged) {
                    UvuLibAssBridge.reloadFonts(
                        handle = assHandle,
                        fontConfigPath = fontConfigPath,
                        defaultFontPath = defaultFontPath,
                        defaultFontFamily = config.font.takeIf { it.isNotBlank() } ?: "sans-serif",
                    )
                }
                SubtitleStyleApplier.applyPrimary(assHandle, config, isConvertedPlainText)
                SubtitleStyleApplier.applySecondary(assHandle, config)
            }
            bumpContentVersionLocked()
        }
    }

    fun setDelayMs(delayMs: Long) {
        subtitleDelayMs = delayMs
        lock.withLock {
            if (assHandle != 0L && selectedExternalTrackId == null && activeMode == ActiveSubtitleMode.LIBASS) {
                UvuLibAssBridge.configurePrune(assHandle, computeAssPruneDelayMs(delayMs))
            }
            bumpContentVersionLocked()
        }
    }

    fun setHdrDimmer(dimmer: Float) {
        val clamped = dimmer.coerceIn(0.4f, 1.0f)
        if (hdrDimmer != clamped) {
            hdrDimmer = clamped
            lock.withLock { bumpContentVersionLocked() }
        }
    }

    /** 请求 libass 下一帧强制重绘（如新建 Bitmap 或从 GL Atlas 回退至 Bitmap 时调用）。 */
    fun forceAssRedraw() {
        if (!lock.tryLock()) return
        try {
            forceAssRedrawLocked()
        } finally {
            lock.unlock()
        }
    }

    /** 设置字幕画布与视频内容区域对齐参数（供 `SubtitleOverlayView` 调用）。 */
    fun setFrameGeometry(geometry: AssFrameGeometry) {
        lock.withLock {
            frameGeometry = geometry
            if (assHandle != 0L && geometry.frameW > 0 && geometry.frameH > 0) {
                UvuLibAssBridge.setFrameGeometry(assHandle, geometry)
                forceAssRedrawLocked()
            }
        }
    }

    // ==================== Embedded Stream Callbacks (from UvuSubtitleRenderer) ====================

    internal fun onEmbeddedFormatChanged(mimeType: String, initData: List<ByteArray>) {
        val lowerMime = mimeType.lowercase()
        val preWarmedCfg = if (lowerMime in SubtitleStyleApplier.LIBASS_EMBEDDED_MIMES) {
            prewarmFontConfigPath(context, styleConfig)
        } else {
            null
        }
        lock.withLock {
            if (selectedExternalTrackId != null) return // 外挂轨独占期间忽略内封推送
            if (preWarmedCfg != null) fontConfigPath = preWarmedCfg
            embeddedCodecMime = mimeType
            lastAssPositionMs = Long.MIN_VALUE
            fallbackCueLines = emptyList()

            when (lowerMime) {
                "text/x-ssa", "text/x-ass", "application/x-subrip", "text/vtt", "application/x-quicktime-tx3g" -> {
                    pgsRenderer.close()
                    vobsubRenderer.close()
                    val (headerBytes, plainText) = resolveEmbeddedAssCodecPrivate(lowerMime, initData, styleConfig)
                    isConvertedPlainText = plainText
                    val h = ensureAssHandleLocked() ?: return
                    if (UvuLibAssBridge.openStreamingTrack(h, headerBytes, computeAssPruneDelayMs(subtitleDelayMs))) {
                        SubtitleStyleApplier.applyPrimary(h, styleConfig, isConvertedPlainText)
                        setActiveModeLocked(ActiveSubtitleMode.LIBASS)
                        bumpContentVersionLocked()
                    }
                }
                "application/pgs" -> {
                    vobsubRenderer.close()
                    if (assHandle != 0L) UvuLibAssBridge.clearTrack(assHandle)
                    isConvertedPlainText = false
                    pgsRenderer.clear()
                    setActiveModeLocked(ActiveSubtitleMode.PGS)
                    bumpContentVersionLocked()
                }
                "application/vobsub" -> {
                    pgsRenderer.close()
                    if (assHandle != 0L) UvuLibAssBridge.clearTrack(assHandle)
                    isConvertedPlainText = false
                    val idxText = initData.firstOrNull()?.let { String(it, StandardCharsets.UTF_8) }.orEmpty()
                    vobsubRenderer.openEmbedded(idxText)
                    setActiveModeLocked(ActiveSubtitleMode.VOBSUB)
                    bumpContentVersionLocked()
                }
                else -> {
                    isConvertedPlainText = false
                    setActiveModeLocked(ActiveSubtitleMode.NONE)
                }
            }
        }
    }

    internal fun onEmbeddedSample(ptsMs: Long, data: ByteArray, length: Int) {
        lock.withLock {
            if (selectedExternalTrackId != null || !subtitleEnabled) return
            val mime = embeddedCodecMime?.lowercase() ?: return
            when (mime) {
                "text/x-ssa", "text/x-ass", "application/x-subrip", "text/vtt", "application/x-quicktime-tx3g" -> {
                    if (assHandle == 0L) return
                    val encoded = encodeEmbeddedTextSampleToAssChunk(mime, ptsMs, data, length) ?: return
                    UvuLibAssBridge.processChunk(assHandle, encoded.chunkBytes, encoded.startMs, encoded.durationMs)
                }
                "application/pgs" -> pgsRenderer.pushEmbeddedSample(ptsMs, data, 0, length)
                "application/vobsub" -> {
                    val slice = if (length == data.size) data else data.copyOf(length)
                    vobsubRenderer.pushEmbeddedSample(ptsMs, slice)
                }
            }
        }
    }

    internal fun onSeek(newPositionMs: Long) {
        val targetPtsMs = (newPositionMs - subtitleDelayMs).coerceAtLeast(0L)
        var asyncPgsSeek = false
        var asyncVobsubSeek = false
        lock.withLock {
            when (activeMode) {
                ActiveSubtitleMode.LIBASS -> {
                    val isLargeSeek = lastAssPositionMs != Long.MIN_VALUE &&
                        abs(newPositionMs - lastAssPositionMs) > ASS_FLUSH_SEEK_THRESHOLD_MS
                    val isBackwardPlainText = isConvertedPlainText &&
                        lastAssPositionMs != Long.MIN_VALUE &&
                        newPositionMs < lastAssPositionMs
                    if (selectedExternalTrackId == null && assHandle != 0L && (isLargeSeek || isBackwardPlainText)) {
                        UvuLibAssBridge.flushEvents(assHandle)
                    }
                    lastAssPositionMs = newPositionMs
                }
                ActiveSubtitleMode.PGS -> {
                    pgsRenderer.resetForSeekSync()
                    asyncPgsSeek = pgsRenderer.hasExternalSource
                }
                ActiveSubtitleMode.VOBSUB -> {
                    vobsubRenderer.seekTo(targetPtsMs)
                    asyncVobsubSeek = vobsubRenderer.hasExternalSource
                }
                ActiveSubtitleMode.TEXT_CUES -> fallbackCueLines = emptyList()
                ActiveSubtitleMode.NONE -> Unit
            }
            bumpContentVersionLocked()
        }

        if (asyncPgsSeek || asyncVobsubSeek) {
            dispatchAsyncExternalSeek(targetPtsMs, asyncPgsSeek, asyncVobsubSeek)
        }
    }

    private fun dispatchAsyncExternalSeek(targetPtsMs: Long, asyncPgsSeek: Boolean, asyncVobsubSeek: Boolean) {
        val gen = externalIoGen.incrementAndGet()
        externalSeekPending = true
        scheduledPrefetchGen.set(-1L)
        runCatching {
            externalIoExecutor.execute {
                if (externalIoGen.get() != gen) return@execute
                try {
                    if (asyncPgsSeek) {
                        pgsRenderer.seekTo(targetPtsMs)
                    } else if (asyncVobsubSeek) {
                        vobsubRenderer.prefetchExternalAt(targetPtsMs)
                    }
                } catch (error: Throwable) {
                    appLogger?.appEvent(
                        "subtitle",
                        "External subtitle seek ignored: ${error::class.java.simpleName}",
                        LogLevel.DEBUG,
                    )
                } finally {
                    if (externalIoGen.get() == gen) {
                        externalSeekPending = false
                        lock.withLock { bumpContentVersionLocked() }
                    }
                }
            }
        }.onFailure { externalSeekPending = false }
    }

    // ==================== Rendering Calls (from SubtitleOverlayView) ====================

    /** 渲染当前时刻 `libass` 帧（主轨与/或副轨）到预乘 ARGB_8888 `Bitmap`（非阻塞 tryLock，锁竞争返回 [RENDER_LOCK_BUSY]）。 */
    fun renderAssToBitmap(videoPtsMs: Long, bitmap: Bitmap, outDirtyRect: IntArray?): Int {
        if (!lock.tryLock()) return RENDER_LOCK_BUSY
        try {
            val renderPrimary = subtitleEnabled && activeMode == ActiveSubtitleMode.LIBASS
            if ((!renderPrimary && !secondaryAssActive) || assHandle == 0L) {
                return UvuLibAssBridge.RENDER_UNCHANGED
            }
            val effectivePts = (videoPtsMs - subtitleDelayMs).coerceAtLeast(0L)
            lastAssPositionMs = effectivePts
            val res = UvuLibAssBridge.renderToBitmap(
                handle = assHandle,
                timeMs = effectivePts,
                bitmap = bitmap,
                hdrDimmer = hdrDimmer,
                outDirtyRect = outDirtyRect,
                renderPrimary = renderPrimary,
            )
            drainAssLogsLocked()
            return res
        } finally {
            lock.unlock()
        }
    }

    /**
     * 单次 `lock.tryLock()` 原子完成 GLES `ALPHA_8` 图集准备与拷贝（支持双 `ASS_Renderer*` 合并图集）：
     * 锁竞争时返回 [RENDER_LOCK_BUSY]，由 UI 层决定延后重试而非回退 Bitmap。
     */
    fun renderAssGlAtlasAtomic(
        videoPtsMs: Long,
        outMeta: IntArray,
        acquireBuffers: (quadCount: Int, atlasBytes: Int) -> Pair<IntArray, ByteBuffer>,
    ): Int {
        if (!lock.tryLock()) return RENDER_LOCK_BUSY
        try {
            val renderPrimary = subtitleEnabled && activeMode == ActiveSubtitleMode.LIBASS
            if ((!renderPrimary && !secondaryAssActive) || assHandle == 0L) {
                return UvuLibAssBridge.RENDER_UNCHANGED
            }
            val effectivePts = (videoPtsMs - subtitleDelayMs).coerceAtLeast(0L)
            lastAssPositionMs = effectivePts
            val res = UvuLibAssBridge.prepareGlAtlas(
                handle = assHandle,
                timeMs = effectivePts,
                hdrDimmer = hdrDimmer,
                outMeta = outMeta,
                renderPrimary = renderPrimary,
            )
            drainAssLogsLocked()
            if (res != UvuLibAssBridge.RENDER_RENDERED) return res
            val quadCount = outMeta[0]
            val atlasW = outMeta[1]
            val atlasH = outMeta[2]
            if (quadCount <= 0 || atlasW <= 0 || atlasH <= 0) return UvuLibAssBridge.RENDER_CLEARED
            val (quadsBuf, atlasBuf) = acquireBuffers(quadCount, atlasW * atlasH)
            return if (UvuLibAssBridge.copyGlAtlas(assHandle, quadsBuf, atlasBuf)) {
                UvuLibAssBridge.RENDER_RENDERED
            } else {
                forceAssRedrawLocked()
                UvuLibAssBridge.RENDER_ERROR
            }
        } finally {
            lock.unlock()
        }
    }

    /** 查询当前时刻 PGS 或 VobSub 位图字幕帧（主线程安全，纯内存 O(log N) 查询，绝不触发网络 I/O）。 */
    fun renderBitmapSubtitleFrame(videoPtsMs: Long): BitmapSubtitleFrame? {
        val mode = currentMode
        if (mode != ActiveSubtitleMode.PGS && mode != ActiveSubtitleMode.VOBSUB) return null
        val effectivePts = (videoPtsMs - subtitleDelayMs).coerceAtLeast(0L)
        val dimmer = hdrDimmer
        return when (mode) {
            ActiveSubtitleMode.PGS -> {
                if (!externalSeekPending && pgsRenderer.needsExternalPrefetch(effectivePts)) {
                    scheduleExternalPrefetch(ActiveSubtitleMode.PGS, effectivePts)
                }
                pgsRenderer.getFrameAt(effectivePts, dimmer, allowExternalIo = false)
            }
            ActiveSubtitleMode.VOBSUB -> {
                if (!externalSeekPending && vobsubRenderer.needsExternalPrefetch(effectivePts)) {
                    scheduleExternalPrefetch(ActiveSubtitleMode.VOBSUB, effectivePts)
                }
                vobsubRenderer.getFrameAt(effectivePts, dimmer, allowExternalIo = false)
            }
        }
    }

    private fun scheduleExternalPrefetch(mode: ActiveSubtitleMode, targetPtsMs: Long) {
        val gen = externalIoGen.get()
        latestPrefetchPtsMs.set(targetPtsMs)
        if (!scheduledPrefetchGen.compareAndSet(-1L, gen)) return
        runCatching {
            externalIoExecutor.execute {
                try {
                    if (externalIoGen.get() != gen) return@execute
                    val pts = latestPrefetchPtsMs.get()
                    val updated = when (mode) {
                        ActiveSubtitleMode.PGS -> pgsRenderer.prefetchExternalTo(pts)
                        ActiveSubtitleMode.VOBSUB -> vobsubRenderer.prefetchExternalAt(pts)
                        else -> false
                    }
                    if (updated && externalIoGen.get() == gen) {
                        lock.withLock { bumpContentVersionLocked() }
                    }
                } catch (error: Throwable) {
                    appLogger?.appEvent(
                        "subtitle",
                        "External subtitle prefetch ignored: ${error::class.java.simpleName}",
                        LogLevel.DEBUG,
                    )
                } finally {
                    scheduledPrefetchGen.compareAndSet(gen, -1L)
                }
            }
        }.onFailure { scheduledPrefetchGen.compareAndSet(gen, -1L) }
    }

    override fun close() {
        externalSelectionGen.incrementAndGet()
        secondarySelectionGen.incrementAndGet()
        externalIoGen.incrementAndGet()
        externalSeekPending = false
        scheduledPrefetchGen.set(-1L)
        runCatching { externalIoExecutor.shutdownNow() }
        lock.withLock {
            mediaGeneration.incrementAndGet()
            externalTracks.clear()
            pendingEmbeddedFonts.clear()
            embeddedFontNames.clear()
            cachedEmbeddedFontCount = 0
            fallbackCueLines = emptyList()
            pgsRenderer.close()
            vobsubRenderer.close()
            if (assHandle != 0L) {
                drainAssLogsLocked()
                UvuLibAssBridge.destroy(assHandle)
                assHandle = 0L
            }
            setActiveModeLocked(ActiveSubtitleMode.NONE)
        }
    }

    // ==================== Private Helpers ====================

    private fun commitExternalSelectionLocked(entry: ExternalSubtitleTrackEntry, expectedSelectionGen: Long): Boolean {
        if (externalSelectionGen.get() != expectedSelectionGen || externalTracks[entry.trackId] !== entry) {
            return false
        }
        externalIoGen.incrementAndGet()
        scheduledPrefetchGen.set(-1L)
        externalSeekPending = false
        selectedExternalTrackId = entry.trackId
        subtitleEnabled = true
        bumpContentVersionLocked()
        return true
    }

    private fun openExternalSource(entry: ExternalSubtitleTrackEntry, expectedSelectionGen: Long): Boolean {
        val payload = prepareExternalSubtitlePayload(entry, styleConfig, context) {
            externalSelectionGen.get() == expectedSelectionGen
        } ?: return false

        return when (payload) {
            is PreparedExternalSubtitlePayload.Sup -> {
                val committed = lock.withLock {
                    if (!commitExternalSelectionLocked(entry, expectedSelectionGen)) return@withLock false
                    vobsubRenderer.close()
                    if (assHandle != 0L) UvuLibAssBridge.clearTrack(assHandle)
                    fallbackCueLines = emptyList()
                    isConvertedPlainText = false
                    pgsRenderer.attachExternalSup(payload.byteSource)
                    setActiveModeLocked(ActiveSubtitleMode.PGS)
                    true
                }
                if (!committed) {
                    runCatching { payload.byteSource.abort() }
                    runCatching { payload.byteSource.close() }
                }
                committed
            }
            is PreparedExternalSubtitlePayload.Vobsub -> {
                val committed = lock.withLock {
                    if (!commitExternalSelectionLocked(entry, expectedSelectionGen)) return@withLock false
                    pgsRenderer.close()
                    if (assHandle != 0L) UvuLibAssBridge.clearTrack(assHandle)
                    fallbackCueLines = emptyList()
                    isConvertedPlainText = false
                    vobsubRenderer.openExternal(payload.idxText, payload.subSource, payload.trackIndex)
                    setActiveModeLocked(ActiveSubtitleMode.VOBSUB)
                    true
                }
                if (!committed) {
                    runCatching { payload.subSource.abort() }
                    runCatching { payload.subSource.close() }
                }
                committed
            }
            is PreparedExternalSubtitlePayload.LibAss -> lock.withLock {
                if (externalSelectionGen.get() != expectedSelectionGen || externalTracks[entry.trackId] !== entry) {
                    return@withLock false
                }
                payload.script.fontConfigPath?.let { fontConfigPath = it }
                val h = ensureAssHandleLocked() ?: return@withLock false
                if (!UvuLibAssBridge.openMemoryTrack(h, payload.script.scriptUtf8)) return@withLock false
                pgsRenderer.close()
                vobsubRenderer.close()
                fallbackCueLines = emptyList()
                isConvertedPlainText = payload.script.isPlainText
                SubtitleStyleApplier.applyPrimary(h, styleConfig, isConvertedPlainText)
                setActiveModeLocked(ActiveSubtitleMode.LIBASS)
                commitExternalSelectionLocked(entry, expectedSelectionGen)
            }
        }
    }

    private fun ensureAssHandleLocked(): Long? {
        if (assHandle != 0L) return assHandle
        // 严禁将每集子集化的 MKV 字体目录写入全局 fonts.conf；内嵌字体统一走 per-episode 内存隔离
        if (fontConfigPath == null) {
            fontConfigPath = UvuLibAssBridge.ensureFontConfigFile(context, extraFontDirsFor(styleConfig)).absolutePath
        }
        defaultFontPath = UvuLibAssBridge.findDefaultFallbackFontPath()

        val fontsDir = styleConfig.fontDir?.takeIf { it.isNotBlank() } ?: SystemFonts.fontDirPath(context)
        val handle = UvuLibAssBridge.create(
            fontsDir = fontsDir,
            fontConfigPath = fontConfigPath,
            defaultFontPath = defaultFontPath,
            defaultFontFamily = styleConfig.font.takeIf { it.isNotBlank() } ?: "sans-serif",
            glyphCacheMax = if (isConstrainedMemory) 1024 else 4096,
            bitmapCacheMb = if (isConstrainedMemory) 8 else 24,
        )
        if (handle == 0L) return null
        assHandle = handle

        if (pendingEmbeddedFonts.isNotEmpty()) {
            pendingEmbeddedFonts.forEach { (name, data) -> UvuLibAssBridge.addFont(handle, name, data) }
            pendingEmbeddedFonts.clear()
            UvuLibAssBridge.reloadFonts(
                handle = handle,
                fontConfigPath = fontConfigPath,
                defaultFontPath = defaultFontPath,
                defaultFontFamily = styleConfig.font.takeIf { it.isNotBlank() } ?: "sans-serif",
            )
        }
        frameGeometry?.takeIf { it.frameW > 0 && it.frameH > 0 }?.let { geom ->
            UvuLibAssBridge.setFrameGeometry(handle, geom)
        }
        SubtitleStyleApplier.applyPrimary(handle, styleConfig, isConvertedPlainText)
        SubtitleStyleApplier.applySecondary(handle, styleConfig)
        return handle
    }

    private fun forceAssRedrawLocked() {
        val geom = frameGeometry ?: return
        if (assHandle != 0L && geom.frameW > 0 && geom.frameH > 0) {
            UvuLibAssBridge.setFrameGeometry(assHandle, geom)
        }
    }

    private fun setActiveModeLocked(mode: ActiveSubtitleMode) {
        activeMode = mode
        activeModeSnapshot = mode
    }

    private fun drainAssLogsLocked() {
        val logger = appLogger ?: return
        val msgs = UvuLibAssBridge.drainLogs(assHandle) ?: return
        for (m in msgs) {
            if (m.isNotBlank()) logger.appEvent("libass", m, LogLevel.WARN)
        }
    }

    private fun bumpContentVersionLocked() {
        _contentVersion.value = _contentVersion.value + 1L
    }
}
