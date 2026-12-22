package io.github.beingnoability.uvuplayer.core.subtitle

import android.content.Context
import android.graphics.Bitmap
import io.github.beingnoability.uvuplayer.core.io.LocalFileByteSource
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.media3.MkvFontLoader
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
import java.io.File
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
 * - 支持内嵌 MKV 字体动态注入（`addEmbeddedFont` + `reloadFonts`）与 `AppLogger` 日志排空；
 * - 严格解析 `MatroskaExtractor` ASS 样本格式（`Dialogue: <start>,<end>,<ReadOrder>,...` -> `ass_process_chunk`）。
 */
internal class SubtitleEngine(
    private val context: Context,
    private val isConstrainedMemory: Boolean,
    private val appLogger: AppLogger? = null,
) : AutoCloseable {

    companion object {
        const val EXTERNAL_TRACK_ID_BASE = 10_000
        const val RENDER_LOCK_BUSY = -100
        private const val ASS_PRUNE_DELAY_MS = 60_000L
        private const val ASS_FLUSH_SEEK_THRESHOLD_MS = 60_000L

        internal data class ParsedMatroskaAssSample(
            val startMs: Long,
            val durationMs: Long,
            val chunkBytes: ByteArray,
        )

        /**
         * 解析 Media3 `MatroskaExtractor` 在 `FLAG_EMIT_RAW_SUBTITLE_DATA` 下输出的 SSA/ASS 样本：
         * 格式为 `"Dialogue: <H:MM:SS.cc>,<H:MM:SS.cc>,<ReadOrder>,<Layer>,<Style>,..."`（或无 Dialogue 前缀的纯 Matroska chunk）。
         * 剥离前两段时间戳后将 `<ReadOrder>,...` 送入 `ass_process_chunk(track, chunk, startMs, durationMs)`。
         */
        internal fun parseMatroskaAssSample(rawBytes: ByteArray, fallbackStartMs: Long): ParsedMatroskaAssSample? {
            if (rawBytes.isEmpty()) return null
            val text = String(rawBytes, StandardCharsets.UTF_8).trimEnd('\u0000', '\r', '\n')
            if (text.isEmpty()) return null

            val prefix = "Dialogue:"
            if (!text.startsWith(prefix, ignoreCase = true)) {
                // 已经是纯 Matroska chunk (<ReadOrder>,<Layer>,...)
                return ParsedMatroskaAssSample(
                    startMs = fallbackStartMs.coerceAtLeast(0L),
                    durationMs = 3_000L,
                    chunkBytes = text.toByteArray(StandardCharsets.UTF_8),
                )
            }
            val afterPrefix = text.substring(prefix.length).trimStart()
            val c1 = afterPrefix.indexOf(',')
            if (c1 <= 0) return null
            val c2 = afterPrefix.indexOf(',', c1 + 1)
            if (c2 <= c1) return null

            val startStr = afterPrefix.substring(0, c1).trim()
            val endStr = afterPrefix.substring(c1 + 1, c2).trim()
            val startMs = parseAssTimestampMs(startStr) ?: fallbackStartMs.coerceAtLeast(0L)
            val endMs = parseAssTimestampMs(endStr) ?: (startMs + 3_000L)
            val durationMs = (endMs - startMs).coerceAtLeast(1L)
            val chunk = afterPrefix.substring(c2 + 1)
            if (chunk.isEmpty()) return null

            return ParsedMatroskaAssSample(
                startMs = startMs,
                durationMs = durationMs,
                chunkBytes = chunk.toByteArray(StandardCharsets.UTF_8),
            )
        }

        internal fun parseAssTimestampMs(ts: String): Long? {
            val parts = ts.split(':')
            if (parts.size != 3) return null
            val h = parts[0].trim().toLongOrNull() ?: return null
            val m = parts[1].trim().toLongOrNull() ?: return null
            val secParts = parts[2].trim().split('.', ',')
            val s = secParts[0].toLongOrNull() ?: return null
            val frac = secParts.getOrNull(1).orEmpty()
            val ms = when (frac.length) {
                0 -> 0L
                1 -> (frac.toLongOrNull() ?: 0L) * 100L
                2 -> (frac.toLongOrNull() ?: 0L) * 10L
                else -> frac.take(3).toLongOrNull() ?: 0L
            }
            return ((h * 3600L + m * 60L + s) * 1000L) + ms
        }

        internal data class ParsedMatroskaSrtSample(
            val durationMs: Long,
            val cueText: String,
        )

        /**
         * 解析 Media3 `MatroskaExtractor` 在 `FLAG_EMIT_RAW_SUBTITLE_DATA` 下输出的 SRT/VTT 样本：
         * Media3 会将单条 `S_TEXT/UTF8` 包装为标准 SRT 块（序号行 + `00:00:00,000 --> 00:00:01,500` + 正文），
         * 此处剥离序号与时间轴头并提取精准持续时长；若已是纯正文则保留并给默认时长。
         */
        internal fun parseMatroskaSrtSample(rawText: String): ParsedMatroskaSrtSample? {
            val cleaned = rawText.trim('\uFEFF', '\u0000', '\r', '\n')
            if (cleaned.isEmpty()) return null
            val lines = cleaned.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            val arrowIdx = lines.indexOfFirst { "-->" in it }
            if (arrowIdx >= 0) {
                val timeLine = lines[arrowIdx]
                val arrowPos = timeLine.indexOf("-->")
                val startStr = timeLine.substring(0, arrowPos).trim()
                val endToken = timeLine.substring(arrowPos + 3).trim().substringBefore(' ').substringBefore('\t')
                val startMs = parseSrtOrVttTimestampMs(startStr)
                val endMs = parseSrtOrVttTimestampMs(endToken)
                val durationMs = if (startMs != null && endMs != null && endMs > startMs) {
                    (endMs - startMs).coerceIn(100L, 60_000L)
                } else {
                    4_000L
                }
                val body = lines.drop(arrowIdx + 1).joinToString("\n").trim()
                if (body.isEmpty()) return null
                return ParsedMatroskaSrtSample(durationMs = durationMs, cueText = body)
            }
            return ParsedMatroskaSrtSample(durationMs = 4_000L, cueText = cleaned)
        }

        private fun parseSrtOrVttTimestampMs(ts: String): Long? {
            val parts = ts.trim().split(':')
            return when (parts.size) {
                3 -> parseAssTimestampMs(ts)
                2 -> {
                    val m = parts[0].trim().toLongOrNull() ?: return null
                    val secParts = parts[1].trim().split('.', ',')
                    val s = secParts[0].toLongOrNull() ?: return null
                    val frac = secParts.getOrNull(1).orEmpty()
                    val ms = when (frac.length) {
                        0 -> 0L
                        1 -> (frac.toLongOrNull() ?: 0L) * 100L
                        2 -> (frac.toLongOrNull() ?: 0L) * 10L
                        else -> frac.take(3).toLongOrNull() ?: 0L
                    }
                    ((m * 60L + s) * 1000L) + ms
                }
                else -> null
            }
        }
    }

    private data class ExternalTrackEntry(
        val trackId: Int,
        val source: ExternalSubtitleSource,
        val ext: String,
    )

    private val lock = ReentrantLock()
    private val nextExternalTrackId = AtomicInteger(EXTERNAL_TRACK_ID_BASE)
    private val externalTracks = LinkedHashMap<Int, ExternalTrackEntry>()

    @Volatile private var selectedExternalTrackId: Int? = null
    @Volatile private var subtitleEnabled: Boolean = true
    @Volatile private var subtitleDelayMs: Long = 0L
    @Volatile private var styleConfig: SubtitleStyleConfig = SubtitleStyleConfig()
    @Volatile private var hdrDimmer: Float = 1.0f
    @Volatile private var activeModeSnapshot: ActiveSubtitleMode = ActiveSubtitleMode.NONE
    @Volatile private var fallbackCueLines: List<String> = emptyList()
    @Volatile private var cachedEmbeddedFontCount: Int = 0

    private var assHandle: Long = 0L
    private var fontConfigPath: String? = null
    private var defaultFontPath: String? = null
    private val embeddedFonts = LinkedHashMap<String, ByteArray>()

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
    private val scheduledPrefetchGen = AtomicLong(-1L)
    private val latestPrefetchPtsMs = AtomicLong(0L)
    @Volatile private var externalSeekPending = false

    // Cached libass frame geometry (re-applied when libass lazily initializes)
    private var geomFrameW = 0
    private var geomFrameH = 0
    private var geomStorageW = 0
    private var geomStorageH = 0
    private var geomMarginT = 0
    private var geomMarginB = 0
    private var geomMarginL = 0
    private var geomMarginR = 0
    private var geomUseMargins = true
    private var geomPar = 1.0

    private val _contentVersion = MutableStateFlow(0L)
    val contentVersion: StateFlow<Long> = _contentVersion.asStateFlow()

    val isAssActive: Boolean
        get() = subtitleEnabled && activeModeSnapshot == ActiveSubtitleMode.LIBASS

    val currentMode: ActiveSubtitleMode
        get() = if (subtitleEnabled) activeModeSnapshot else ActiveSubtitleMode.NONE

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
            if (lines.isNotEmpty()) {
                setActiveModeLocked(ActiveSubtitleMode.TEXT_CUES)
            }
            bumpContentVersionLocked()
        }
    }

    /** 列出已注册的外挂合成字幕轨（供 `Media3PlayerEngine` 与内封轨合并输出）。 */
    fun externalTrackInfos(): List<TrackInfo> = lock.withLock {
        externalTracks.values.map { entry ->
            TrackInfo(
                id = entry.trackId,
                type = TrackType.SUBTITLE,
                title = entry.source.displayName,
                lang = null,
                codec = entry.ext.ifBlank { "ext" },
                external = true,
                selected = subtitleEnabled && selectedExternalTrackId == entry.trackId,
            )
        }
    }

    /**
     * 注册外挂字幕并按需立即激活（零视频重载、200 MiB `.sup` 零落盘）。
     * 若 `selectImmediately == true` 且打开失败，会回滚注册并返回 `null`，避免产生死轨或误关内封字幕。
     */
    fun addExternalSubtitle(source: ExternalSubtitleSource, selectImmediately: Boolean = true): Int? {
        val ext = source.displayName.substringAfterLast('.', "").lowercase()
        val id = nextExternalTrackId.getAndIncrement()
        val entry = ExternalTrackEntry(id, source, ext)
        lock.withLock {
            externalTracks[id] = entry
        }
        if (selectImmediately) {
            if (!selectExternalTrack(id)) {
                lock.withLock {
                    if (externalTracks[id] === entry) externalTracks.remove(id)
                }
                return null
            }
        }
        return id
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
                // 从外挂切回内封时重置旧外挂状态，等待 UvuSubtitleRenderer 推入内封格式
                pgsRenderer.close()
                vobsubRenderer.close()
                if (assHandle != 0L) UvuLibAssBridge.clearTrack(assHandle)
                fallbackCueLines = emptyList()
                isConvertedPlainText = false
                setActiveModeLocked(ActiveSubtitleMode.NONE)
                bumpContentVersionLocked()
            } else {
                // 暂停态下关闭再开启内封字幕：强制刷新版本与 libass 重绘标记
                forceAssRedrawLocked()
                bumpContentVersionLocked()
            }
        }
    }

    /** 清空单集状态（切集/加载新视频时调用，释放内嵌字体与轨道，保留原生 `libass` 上下文）。 */
    fun resetForNewMedia() {
        externalSelectionGen.incrementAndGet()
        externalIoGen.incrementAndGet()
        scheduledPrefetchGen.set(-1L)
        externalSeekPending = false
        subtitleDelayMs = 0L
        lock.withLock {
            externalTracks.clear()
            selectedExternalTrackId = null
            subtitleEnabled = true
            embeddedCodecMime = null
            isConvertedPlainText = false
            fallbackCueLines = emptyList()
            lastAssPositionMs = Long.MIN_VALUE
            setActiveModeLocked(ActiveSubtitleMode.NONE)
            embeddedFonts.clear()
            cachedEmbeddedFontCount = 0
            pgsRenderer.close()
            vobsubRenderer.close()
            if (assHandle != 0L) {
                UvuLibAssBridge.clearTrack(assHandle)
                UvuLibAssBridge.clearFonts(assHandle)
            }
            bumpContentVersionLocked()
        }
    }

    /** 注入 MKV 内嵌字体（[MkvFontLoader] 异步调用）。 */
    fun addEmbeddedFont(name: String, bytes: ByteArray) {
        lock.withLock {
            embeddedFonts[name] = bytes
            cachedEmbeddedFontCount = embeddedFonts.size
            if (assHandle != 0L) {
                UvuLibAssBridge.addFont(assHandle, name, bytes)
            }
        }
    }

    /** 字体批次加载完毕后热刷新 `libass` 字体表（触发下一帧重绘）。 */
    fun reloadFonts() {
        // 预先在锁外确保 fonts.conf 已落盘，再进锁刷新；UI 渲染线程用 tryLock 避免主线程卡帧
        val cfgPath = runCatching { UvuLibAssBridge.ensureFontConfigFile(context).absolutePath }.getOrNull()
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
        lock.withLock {
            styleConfig = config
            if (assHandle != 0L) {
                applyStyleLocked(assHandle, config)
            }
            bumpContentVersionLocked()
        }
    }

    fun setDelayMs(delayMs: Long) {
        subtitleDelayMs = delayMs
        lock.withLock { bumpContentVersionLocked() }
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
    fun setFrameGeometry(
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
    ) {
        lock.withLock {
            geomFrameW = frameW
            geomFrameH = frameH
            geomStorageW = storageW
            geomStorageH = storageH
            geomMarginT = marginT
            geomMarginB = marginB
            geomMarginL = marginL
            geomMarginR = marginR
            geomUseMargins = useMargins
            geomPar = par
            if (assHandle != 0L && frameW > 0 && frameH > 0) {
                UvuLibAssBridge.setFrameGeometry(
                    handle = assHandle,
                    frameW = frameW,
                    frameH = frameH,
                    storageW = storageW,
                    storageH = storageH,
                    marginT = marginT,
                    marginB = marginB,
                    marginL = marginL,
                    marginR = marginR,
                    useMargins = useMargins,
                    par = par,
                )
                forceAssRedrawLocked()
            }
        }
    }

    // ==================== Embedded Stream Callbacks (from UvuSubtitleRenderer) ====================

    internal fun onEmbeddedFormatChanged(mimeType: String, initData: List<ByteArray>) {
        // 先在锁外写好 fonts.conf，缩短锁持有时间
        val preWarmedCfg = if (mimeType.lowercase() in setOf("text/x-ssa", "text/x-ass", "application/x-subrip", "text/vtt")) {
            runCatching { UvuLibAssBridge.ensureFontConfigFile(context).absolutePath }.getOrNull()
        } else {
            null
        }
        lock.withLock {
            if (selectedExternalTrackId != null) return // 外挂轨独占期间忽略内封推送
            if (preWarmedCfg != null) fontConfigPath = preWarmedCfg
            embeddedCodecMime = mimeType
            lastAssPositionMs = Long.MIN_VALUE
            fallbackCueLines = emptyList()

            when (mimeType.lowercase()) {
                "text/x-ssa", "text/x-ass" -> {
                    pgsRenderer.close()
                    vobsubRenderer.close()
                    isConvertedPlainText = false
                    val h = ensureAssHandleLocked() ?: return
                    // MatroskaExtractor 将真实 MKV CodecPrivate 放在 initializationData[1]（[0] 是格式行）
                    val codecPrivate = initData.getOrNull(1)
                        ?.takeIf { it.isNotEmpty() }
                        ?: initData.getOrNull(0)
                        ?: SrtToAssConverter.buildAssHeader(styleConfig).toByteArray(StandardCharsets.UTF_8)
                    val ok = UvuLibAssBridge.openStreamingTrack(h, codecPrivate, ASS_PRUNE_DELAY_MS)
                    if (ok) {
                        applyStyleLocked(h, styleConfig)
                        setActiveModeLocked(ActiveSubtitleMode.LIBASS)
                        bumpContentVersionLocked()
                    }
                }
                "application/x-subrip", "text/vtt" -> {
                    pgsRenderer.close()
                    vobsubRenderer.close()
                    isConvertedPlainText = true
                    val h = ensureAssHandleLocked() ?: return
                    val header = SrtToAssConverter.buildAssHeader(styleConfig).toByteArray(StandardCharsets.UTF_8)
                    if (UvuLibAssBridge.openStreamingTrack(h, header, ASS_PRUNE_DELAY_MS)) {
                        applyStyleLocked(h, styleConfig)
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
                    val idxBytes = initData.firstOrNull()
                    val idxText = idxBytes?.let { String(it, StandardCharsets.UTF_8) }.orEmpty()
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
                "text/x-ssa", "text/x-ass" -> {
                    if (assHandle == 0L) return
                    val slice = if (length == data.size) data else data.copyOf(length)
                    val parsed = parseMatroskaAssSample(slice, ptsMs) ?: return
                    UvuLibAssBridge.processChunk(assHandle, parsed.chunkBytes, parsed.startMs, parsed.durationMs)
                }
                "application/x-subrip", "text/vtt" -> {
                    if (assHandle == 0L) return
                    val raw = String(data, 0, length, StandardCharsets.UTF_8).trimEnd('\u0000')
                    val parsed = parseMatroskaSrtSample(raw) ?: return
                    val assText = SrtToAssConverter.convertCueTextToAss(parsed.cueText)
                    if (assText.isEmpty()) return
                    // 确定性 ReadOrder：配合 ass_set_check_readorder(1) 避免短距离回拖重复堆叠同一字幕行
                    val clampedPts = ptsMs.coerceAtLeast(0L)
                    val ro = (((clampedPts * 31L) xor assText.hashCode().toLong()).toInt() and 0x7FFFFFFF)
                    val chunk = "$ro,0,Default,,0,0,0,,$assText".toByteArray(StandardCharsets.UTF_8)
                    UvuLibAssBridge.processChunk(assHandle, chunk, clampedPts, parsed.durationMs)
                }
                "application/pgs" -> {
                    pgsRenderer.pushEmbeddedSample(ptsMs, data, 0, length)
                }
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
                    // 仅对大跳 (>60s) 或转换型纯文本 SRT/VTT 回拖刷新流式事件；ASS 短跳回依靠 ReadOrder 去重保留在屏特效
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
                ActiveSubtitleMode.TEXT_CUES -> {
                    fallbackCueLines = emptyList()
                }
                ActiveSubtitleMode.NONE -> Unit
            }
            bumpContentVersionLocked()
        }

        if (asyncPgsSeek || asyncVobsubSeek) {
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
                    } catch (_: Throwable) {
                        // 网络瞬断或源已关闭时静默忽略，等待下次预读重试
                    } finally {
                        if (externalIoGen.get() == gen) {
                            externalSeekPending = false
                            lock.withLock { bumpContentVersionLocked() }
                        }
                    }
                }
            }.onFailure {
                externalSeekPending = false
            }
        }
    }

    // ==================== Rendering Calls (from SubtitleOverlayView) ====================

    /** 渲染当前时刻 `libass` 帧到预乘 ARGB_8888 `Bitmap`（非阻塞 tryLock，锁竞争返回 [RENDER_LOCK_BUSY]）。 */
    fun renderAssToBitmap(videoPtsMs: Long, bitmap: Bitmap, outDirtyRect: IntArray?): Int {
        if (!lock.tryLock()) return RENDER_LOCK_BUSY
        try {
            if (!subtitleEnabled || activeMode != ActiveSubtitleMode.LIBASS || assHandle == 0L) {
                return UvuLibAssBridge.RENDER_UNCHANGED
            }
            val effectivePts = (videoPtsMs - subtitleDelayMs).coerceAtLeast(0L)
            lastAssPositionMs = effectivePts
            val res = UvuLibAssBridge.renderToBitmap(assHandle, effectivePts, bitmap, hdrDimmer, outDirtyRect)
            drainAssLogsLocked()
            return res
        } finally {
            lock.unlock()
        }
    }

    /**
     * 单次 `lock.tryLock()` 原子完成 GLES `ALPHA_8` 图集准备与拷贝：
     * 彻底消除 prepare 与 copy 两次加锁间隙的锁竞争、native 缓冲区并发释放与误跌落 `GONE` Bitmap 路径。
     * 锁竞争时返回 [RENDER_LOCK_BUSY]，由 UI 层决定延后重试而非回退 Bitmap。
     */
    fun renderAssGlAtlasAtomic(
        videoPtsMs: Long,
        outMeta: IntArray,
        acquireBuffers: (quadCount: Int, atlasBytes: Int) -> Pair<IntArray, ByteBuffer>,
    ): Int {
        if (!lock.tryLock()) return RENDER_LOCK_BUSY
        try {
            if (!subtitleEnabled || activeMode != ActiveSubtitleMode.LIBASS || assHandle == 0L) {
                return UvuLibAssBridge.RENDER_UNCHANGED
            }
            val effectivePts = (videoPtsMs - subtitleDelayMs).coerceAtLeast(0L)
            lastAssPositionMs = effectivePts
            val res = UvuLibAssBridge.prepareGlAtlas(assHandle, effectivePts, hdrDimmer, outMeta)
            drainAssLogsLocked()
            if (res != UvuLibAssBridge.RENDER_RENDERED) return res
            val quadCount = outMeta[0]
            val atlasW = outMeta[1]
            val atlasH = outMeta[2]
            if (quadCount <= 0 || atlasW <= 0 || atlasH <= 0) {
                return UvuLibAssBridge.RENDER_CLEARED
            }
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

    /**
     * 查询当前时刻 PGS 或 VobSub 位图字幕帧（主线程安全，纯内存 O(log N) 查询，绝不触发网络 I/O）。
     * 若外挂 `.sup`/`.sub` 需要预读下一批字幕段，自动合并派发至后台 `uvu-sub-io` 线程并在就绪后刷新 `contentVersion`。
     */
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
            else -> null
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
                } catch (_: Throwable) {
                    // 网络异常或已切轨时安全忽略
                } finally {
                    scheduledPrefetchGen.compareAndSet(gen, -1L)
                }
            }
        }.onFailure {
            scheduledPrefetchGen.compareAndSet(gen, -1L)
        }
    }

    override fun close() {
        externalSelectionGen.incrementAndGet()
        externalIoGen.incrementAndGet()
        externalSeekPending = false
        scheduledPrefetchGen.set(-1L)
        runCatching { externalIoExecutor.shutdownNow() }
        lock.withLock {
            externalTracks.clear()
            embeddedFonts.clear()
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

    private fun commitExternalSelectionLocked(entry: ExternalTrackEntry, expectedSelectionGen: Long): Boolean {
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

    private fun openExternalSource(entry: ExternalTrackEntry, expectedSelectionGen: Long): Boolean {
        if (externalSelectionGen.get() != expectedSelectionGen) return false
        val src = entry.source
        val ext = entry.ext
        return when (ext) {
            "sup" -> {
                val byteSource = openByteSource(src.localPath, src.byteSourceFactory) ?: return false
                var committed = false
                lock.withLock {
                    if (commitExternalSelectionLocked(entry, expectedSelectionGen)) {
                        vobsubRenderer.close()
                        if (assHandle != 0L) UvuLibAssBridge.clearTrack(assHandle)
                        fallbackCueLines = emptyList()
                        isConvertedPlainText = false
                        pgsRenderer.attachExternalSup(byteSource)
                        setActiveModeLocked(ActiveSubtitleMode.PGS)
                        committed = true
                    }
                }
                if (!committed) {
                    runCatching { byteSource.abort() }
                    runCatching { byteSource.close() }
                }
                committed
            }
            "idx" -> {
                val idxBytes = readSmallFileBytes(src.localPath, src.byteSourceFactory, maxBytes = 4 * 1024 * 1024)
                    ?: return false
                if (externalSelectionGen.get() != expectedSelectionGen) return false
                val subPath = src.companionLocalPath ?: src.localPath?.let { p ->
                    p.substringBeforeLast('.') + ".sub"
                }?.takeIf { File(it).isFile }
                val subSource = openByteSource(subPath, src.companionByteSourceFactory) ?: return false
                val idxText = SrtToAssConverter.decodeTextBytes(idxBytes)
                var committed = false
                lock.withLock {
                    if (commitExternalSelectionLocked(entry, expectedSelectionGen)) {
                        pgsRenderer.close()
                        if (assHandle != 0L) UvuLibAssBridge.clearTrack(assHandle)
                        fallbackCueLines = emptyList()
                        isConvertedPlainText = false
                        vobsubRenderer.openExternal(idxText, subSource)
                        setActiveModeLocked(ActiveSubtitleMode.VOBSUB)
                        committed = true
                    }
                }
                if (!committed) {
                    runCatching { subSource.abort() }
                    runCatching { subSource.close() }
                }
                committed
            }
            "ass", "ssa" -> {
                val raw = readSmallFileBytes(src.localPath, src.byteSourceFactory, maxBytes = 32 * 1024 * 1024)
                    ?: return false
                if (externalSelectionGen.get() != expectedSelectionGen) return false
                val decodedUtf8 = SrtToAssConverter.decodeTextBytes(raw).toByteArray(StandardCharsets.UTF_8)
                val preWarmedCfg = runCatching { UvuLibAssBridge.ensureFontConfigFile(context).absolutePath }.getOrNull()
                lock.withLock {
                    if (externalSelectionGen.get() != expectedSelectionGen || externalTracks[entry.trackId] !== entry) {
                        return false
                    }
                    if (preWarmedCfg != null) fontConfigPath = preWarmedCfg
                    val h = ensureAssHandleLocked() ?: return false
                    if (!UvuLibAssBridge.openMemoryTrack(h, decodedUtf8)) return false
                    pgsRenderer.close()
                    vobsubRenderer.close()
                    fallbackCueLines = emptyList()
                    isConvertedPlainText = false
                    applyStyleLocked(h, styleConfig)
                    setActiveModeLocked(ActiveSubtitleMode.LIBASS)
                    commitExternalSelectionLocked(entry, expectedSelectionGen)
                }
            }
            "srt", "vtt" -> {
                val raw = readSmallFileBytes(src.localPath, src.byteSourceFactory, maxBytes = 16 * 1024 * 1024)
                    ?: return false
                if (externalSelectionGen.get() != expectedSelectionGen) return false
                val text = SrtToAssConverter.decodeTextBytes(raw)
                val assScript = SrtToAssConverter.convertFullScript(text, styleConfig).toByteArray(StandardCharsets.UTF_8)
                val preWarmedCfg = runCatching { UvuLibAssBridge.ensureFontConfigFile(context).absolutePath }.getOrNull()
                lock.withLock {
                    if (externalSelectionGen.get() != expectedSelectionGen || externalTracks[entry.trackId] !== entry) {
                        return false
                    }
                    if (preWarmedCfg != null) fontConfigPath = preWarmedCfg
                    val h = ensureAssHandleLocked() ?: return false
                    if (!UvuLibAssBridge.openMemoryTrack(h, assScript)) return false
                    pgsRenderer.close()
                    vobsubRenderer.close()
                    fallbackCueLines = emptyList()
                    isConvertedPlainText = true
                    applyStyleLocked(h, styleConfig)
                    setActiveModeLocked(ActiveSubtitleMode.LIBASS)
                    commitExternalSelectionLocked(entry, expectedSelectionGen)
                }
            }
            else -> false
        }
    }

    private fun openByteSource(localPath: String?, factory: (() -> MediaByteSource)?): MediaByteSource? {
        if (factory != null) {
            return runCatching { factory() }.getOrNull()
        }
        val f = localPath?.let(::File)?.takeIf { it.isFile && it.canRead() } ?: return null
        return runCatching { LocalFileByteSource(f) }.getOrNull()
    }

    private fun readSmallFileBytes(
        localPath: String?,
        factory: (() -> MediaByteSource)?,
        maxBytes: Int,
    ): ByteArray? {
        if (localPath != null) {
            val f = File(localPath)
            if (f.isFile && f.canRead() && f.length() in 1L..maxBytes.toLong()) {
                return runCatching { f.readBytes() }.getOrNull()
            }
        }
        val bs = factory?.let { runCatching { it() }.getOrNull() } ?: return null
        return bs.use { source ->
            val len = source.length
            if (len !in 1L..maxBytes.toLong()) return@use null
            val out = ByteArray(len.toInt())
            var off = 0
            while (off < out.size) {
                val r = source.readAt(off.toLong(), out, off, out.size - off)
                if (r <= 0) break
                off += r
            }
            if (off > 0) out.copyOf(off) else null
        }
    }

    private fun ensureAssHandleLocked(): Long? {
        if (assHandle != 0L) return assHandle
        // 严禁将每集子集化的 MKV 字体目录写入全局 fonts.conf（避免跨集字体污染产生豆腐块 □□□ 与频繁 Fontconfig 重扫）；
        // 内嵌字体统一通过 per-episode 内存 ass_add_font / ass_clear_fonts 精准隔离。
        if (fontConfigPath == null) {
            fontConfigPath = UvuLibAssBridge.ensureFontConfigFile(context).absolutePath
        }
        defaultFontPath = UvuLibAssBridge.findDefaultFallbackFontPath()

        val fontsDir = styleConfig.fontDir?.takeIf { it.isNotBlank() } ?: SystemFonts.fontDirPath(context)
        val glyphMax = if (isConstrainedMemory) 1024 else 4096
        val bitmapCacheMb = if (isConstrainedMemory) 8 else 24

        val handle = UvuLibAssBridge.create(
            fontsDir = fontsDir,
            fontConfigPath = fontConfigPath,
            defaultFontPath = defaultFontPath,
            defaultFontFamily = styleConfig.font.takeIf { it.isNotBlank() } ?: "sans-serif",
            glyphCacheMax = glyphMax,
            bitmapCacheMb = bitmapCacheMb,
        )
        if (handle == 0L) return null
        assHandle = handle

        // Re-inject any MKV fonts extracted before libass was initialized
        if (embeddedFonts.isNotEmpty()) {
            embeddedFonts.forEach { (name, data) ->
                UvuLibAssBridge.addFont(handle, name, data)
            }
            UvuLibAssBridge.reloadFonts(
                handle = handle,
                fontConfigPath = fontConfigPath,
                defaultFontPath = defaultFontPath,
                defaultFontFamily = styleConfig.font.takeIf { it.isNotBlank() } ?: "sans-serif",
            )
        }
        if (geomFrameW > 0 && geomFrameH > 0) {
            UvuLibAssBridge.setFrameGeometry(
                handle, geomFrameW, geomFrameH, geomStorageW, geomStorageH,
                geomMarginT, geomMarginB, geomMarginL, geomMarginR, geomUseMargins, geomPar,
            )
        }
        applyStyleLocked(handle, styleConfig)
        return handle
    }

    private fun applyStyleLocked(handle: Long, config: SubtitleStyleConfig) {
        val rawMode = when (config.styleOverride.lowercase()) {
            "force", "yes" -> UvuLibAssBridge.OVERRIDE_MODE_FORCE
            "scale" -> UvuLibAssBridge.OVERRIDE_MODE_SCALE
            else -> UvuLibAssBridge.OVERRIDE_MODE_NO
        }
        // 纯文本 SRT/VTT 转换轨始终以 FORCE 模式响应用户的实时字号/颜色/描边/粗体/字体滑块（覆盖 no 与 scale）
        val mode = if (isConvertedPlainText) {
            UvuLibAssBridge.OVERRIDE_MODE_FORCE
        } else {
            rawMode
        }
        val primaryArgb = parseColorHexToArgb(config.color, defaultArgb = 0xFFFFFFFF.toInt())
        UvuLibAssBridge.setStyleOverride(
            handle = handle,
            mode = mode,
            fontScale = config.scale.toDouble().coerceIn(0.4, 2.5),
            fontName = config.font.takeIf { it.isNotBlank() },
            fontSize = 20.0,
            primaryColorAssRgba = UvuLibAssBridge.argbToLibAssColor(primaryArgb),
            outlineColorAssRgba = UvuLibAssBridge.argbToLibAssColor(0xFF000000.toInt()),
            backColorAssRgba = UvuLibAssBridge.argbToLibAssColor(0x99000000.toInt()),
            bold = config.bold,
            outline = config.borderSize.toDouble().coerceIn(0.0, 6.0),
            shadow = 0.8,
            borderStyle = 1,
            marginV = 24,
            linePosition = 0.0,
        )
    }

    private fun forceAssRedrawLocked() {
        if (assHandle != 0L && geomFrameW > 0 && geomFrameH > 0) {
            UvuLibAssBridge.setFrameGeometry(
                assHandle, geomFrameW, geomFrameH, geomStorageW, geomStorageH,
                geomMarginT, geomMarginB, geomMarginL, geomMarginR, geomUseMargins, geomPar,
            )
        }
    }

    private fun setActiveModeLocked(mode: ActiveSubtitleMode) {
        activeMode = mode
        activeModeSnapshot = mode
    }

    private fun parseColorHexToArgb(raw: String, defaultArgb: Int): Int {
        val clean = raw.trim().removePrefix("#")
        return when (clean.length) {
            6 -> (0xFF shl 24) or (clean.toIntOrNull(16) ?: (defaultArgb and 0xFFFFFF))
            8 -> clean.toLongOrNull(16)?.toInt() ?: defaultArgb
            else -> defaultArgb
        }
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
