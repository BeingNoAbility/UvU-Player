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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

internal enum class ActiveSubtitleMode {
    NONE,
    LIBASS,
    PGS,
    VOBSUB,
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

    private val lock = Any()
    private val nextExternalTrackId = AtomicInteger(EXTERNAL_TRACK_ID_BASE)
    private val externalTracks = LinkedHashMap<Int, ExternalTrackEntry>()

    @Volatile private var selectedExternalTrackId: Int? = null
    @Volatile private var subtitleEnabled: Boolean = true
    @Volatile private var subtitleDelayMs: Long = 0L
    @Volatile private var styleConfig: SubtitleStyleConfig = SubtitleStyleConfig()
    @Volatile private var hdrDimmer: Float = 1.0f

    private var assHandle: Long = 0L
    private var fontConfigPath: String? = null
    private var defaultFontPath: String? = null
    private val embeddedFonts = LinkedHashMap<String, ByteArray>()

    private var activeMode: ActiveSubtitleMode = ActiveSubtitleMode.NONE
    private var embeddedCodecMime: String? = null
    private var embeddedSrtReadOrder: Int = 0
    private var lastAssPositionMs: Long = Long.MIN_VALUE

    private val pgsRenderer = StreamingPgsRenderer()
    private val vobsubRenderer = VobsubSubtitleRenderer()

    // 专职后台线程执行外挂 .sup / .sub 流式预读与二分 Seek，彻底杜绝主线程 NetworkOnMainThreadException 与锁竞争
    private val externalIoExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "uvu-sub-io").apply { isDaemon = true }
    }
    private val externalIoGen = AtomicLong(0L)
    private val externalPrefetchScheduled = AtomicBoolean(false)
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
        get() = synchronized(lock) { activeMode == ActiveSubtitleMode.LIBASS && subtitleEnabled }

    val currentMode: ActiveSubtitleMode
        get() = synchronized(lock) { if (subtitleEnabled) activeMode else ActiveSubtitleMode.NONE }

    val currentDelayMs: Long get() = subtitleDelayMs
    val currentHdrDimmer: Float get() = hdrDimmer
    val activeExternalTrackId: Int? get() = selectedExternalTrackId
    val embeddedFontCount: Int get() = synchronized(lock) { embeddedFonts.size }

    /** 列出已注册的外挂合成字幕轨（供 `Media3PlayerEngine` 与内封轨合并输出）。 */
    fun externalTrackInfos(): List<TrackInfo> = synchronized(lock) {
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

    /** 注册外挂字幕并立即激活（零视频重载、200 MiB `.sup` 零落盘）。返回分配的合成轨 ID。 */
    fun addExternalSubtitle(source: ExternalSubtitleSource, selectImmediately: Boolean = true): Int {
        val ext = source.displayName.substringAfterLast('.', "").lowercase()
        val id = nextExternalTrackId.getAndIncrement()
        synchronized(lock) {
            externalTracks[id] = ExternalTrackEntry(id, source, ext)
        }
        if (selectImmediately) {
            selectExternalTrack(id)
        }
        return id
    }

    /** 激活指定外挂字幕轨（同步切轨，不重启视频解码器）。 */
    fun selectExternalTrack(trackId: Int): Boolean {
        val entry = synchronized(lock) { externalTracks[trackId] } ?: return false
        val opened = openExternalSource(entry)
        if (opened) {
            externalIoGen.incrementAndGet()
            externalPrefetchScheduled.set(false)
            externalSeekPending = false
            synchronized(lock) {
                selectedExternalTrackId = trackId
                subtitleEnabled = true
                bumpContentVersionLocked()
            }
        }
        return opened
    }

    /** 切回内封字幕（取消当前外挂轨）或彻底关闭字幕。 */
    fun selectEmbeddedOrOff(enabled: Boolean) {
        externalIoGen.incrementAndGet()
        externalPrefetchScheduled.set(false)
        externalSeekPending = false
        synchronized(lock) {
            val wasExternal = selectedExternalTrackId != null
            selectedExternalTrackId = null
            subtitleEnabled = enabled
            if (!enabled) {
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
                activeMode = ActiveSubtitleMode.NONE
                bumpContentVersionLocked()
            }
        }
    }

    /** 清空单集状态（切集/加载新视频时调用，释放内嵌字体与轨道，保留原生 `libass` 上下文）。 */
    fun resetForNewMedia() {
        externalIoGen.incrementAndGet()
        externalPrefetchScheduled.set(false)
        externalSeekPending = false
        synchronized(lock) {
            externalTracks.clear()
            selectedExternalTrackId = null
            subtitleEnabled = true
            embeddedCodecMime = null
            embeddedSrtReadOrder = 0
            lastAssPositionMs = Long.MIN_VALUE
            activeMode = ActiveSubtitleMode.NONE
            embeddedFonts.clear()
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
        synchronized(lock) {
            embeddedFonts[name] = bytes
            if (assHandle != 0L) {
                UvuLibAssBridge.addFont(assHandle, name, bytes)
            }
        }
    }

    /** 字体批次加载完毕后热刷新 `libass` 字体表（触发下一帧重绘）。 */
    fun reloadFonts() {
        synchronized(lock) {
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
        synchronized(lock) {
            styleConfig = config
            if (assHandle != 0L) {
                applyStyleLocked(assHandle, config)
            }
            bumpContentVersionLocked()
        }
    }

    fun setDelayMs(delayMs: Long) {
        subtitleDelayMs = delayMs
        synchronized(lock) { bumpContentVersionLocked() }
    }

    fun setHdrDimmer(dimmer: Float) {
        val clamped = dimmer.coerceIn(0.4f, 1.0f)
        if (hdrDimmer != clamped) {
            hdrDimmer = clamped
            synchronized(lock) { bumpContentVersionLocked() }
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
        synchronized(lock) {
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
            }
        }
    }

    // ==================== Embedded Stream Callbacks (from UvuSubtitleRenderer) ====================

    internal fun onEmbeddedFormatChanged(mimeType: String, initData: List<ByteArray>) {
        synchronized(lock) {
            if (selectedExternalTrackId != null) return // 外挂轨独占期间忽略内封推送
            embeddedCodecMime = mimeType
            embeddedSrtReadOrder = 0
            lastAssPositionMs = Long.MIN_VALUE

            when (mimeType.lowercase()) {
                "text/x-ssa", "text/x-ass" -> {
                    val h = ensureAssHandleLocked() ?: return
                    // MatroskaExtractor 将真实 MKV CodecPrivate 放在 initializationData[1]（[0] 是格式行）
                    val codecPrivate = initData.getOrNull(1)
                        ?.takeIf { it.isNotEmpty() }
                        ?: initData.getOrNull(0)
                        ?: SrtToAssConverter.buildAssHeader(styleConfig).toByteArray(StandardCharsets.UTF_8)
                    val ok = UvuLibAssBridge.openStreamingTrack(h, codecPrivate, ASS_PRUNE_DELAY_MS)
                    if (ok) {
                        activeMode = ActiveSubtitleMode.LIBASS
                        bumpContentVersionLocked()
                    }
                }
                "application/x-subrip", "text/vtt" -> {
                    val h = ensureAssHandleLocked() ?: return
                    val header = SrtToAssConverter.buildAssHeader(styleConfig).toByteArray(StandardCharsets.UTF_8)
                    if (UvuLibAssBridge.openStreamingTrack(h, header, ASS_PRUNE_DELAY_MS)) {
                        activeMode = ActiveSubtitleMode.LIBASS
                        bumpContentVersionLocked()
                    }
                }
                "application/pgs" -> {
                    pgsRenderer.clear()
                    activeMode = ActiveSubtitleMode.PGS
                    bumpContentVersionLocked()
                }
                "application/vobsub" -> {
                    val idxBytes = initData.firstOrNull()
                    val idxText = idxBytes?.let { String(it, StandardCharsets.UTF_8) }.orEmpty()
                    vobsubRenderer.openEmbedded(idxText)
                    activeMode = ActiveSubtitleMode.VOBSUB
                    bumpContentVersionLocked()
                }
                else -> {
                    activeMode = ActiveSubtitleMode.NONE
                }
            }
        }
    }

    internal fun onEmbeddedSample(ptsMs: Long, data: ByteArray, length: Int) {
        synchronized(lock) {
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
                    val ro = embeddedSrtReadOrder++
                    val chunk = "$ro,0,Default,,0,0,0,,$assText".toByteArray(StandardCharsets.UTF_8)
                    UvuLibAssBridge.processChunk(assHandle, chunk, ptsMs.coerceAtLeast(0L), parsed.durationMs)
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
        synchronized(lock) {
            when (activeMode) {
                ActiveSubtitleMode.LIBASS -> {
                    // 仅对大跳 (>60s) 刷新流式 ASS 事件；短跳回保留在屏特效，依靠 ass_set_check_readorder(1) 去重
                    if (selectedExternalTrackId == null && assHandle != 0L &&
                        lastAssPositionMs != Long.MIN_VALUE &&
                        abs(newPositionMs - lastAssPositionMs) > ASS_FLUSH_SEEK_THRESHOLD_MS
                    ) {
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
                ActiveSubtitleMode.NONE -> Unit
            }
            bumpContentVersionLocked()
        }

        if (asyncPgsSeek || asyncVobsubSeek) {
            val gen = externalIoGen.incrementAndGet()
            externalSeekPending = true
            externalPrefetchScheduled.set(false)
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
                            synchronized(lock) { bumpContentVersionLocked() }
                        }
                    }
                }
            }.onFailure {
                externalSeekPending = false
            }
        }
    }

    // ==================== Rendering Calls (from SubtitleOverlayView) ====================

    /** 渲染当前时刻 `libass` 帧到预乘 ARGB_8888 `Bitmap`（脏区直写，零 JVM 字节数组分配）。 */
    fun renderAssToBitmap(videoPtsMs: Long, bitmap: Bitmap, outDirtyRect: IntArray?): Int {
        synchronized(lock) {
            if (!subtitleEnabled || activeMode != ActiveSubtitleMode.LIBASS || assHandle == 0L) {
                return UvuLibAssBridge.RENDER_UNCHANGED
            }
            val effectivePts = (videoPtsMs - subtitleDelayMs).coerceAtLeast(0L)
            lastAssPositionMs = effectivePts
            val res = UvuLibAssBridge.renderToBitmap(assHandle, effectivePts, bitmap, hdrDimmer, outDirtyRect)
            drainAssLogsLocked()
            return res
        }
    }

    /** 准备当前时刻 `libass` GLES `ALPHA_8` 字形图集（API 29+ 硬件合成路径）。 */
    fun prepareAssGlAtlas(videoPtsMs: Long, outMeta: IntArray): Int {
        synchronized(lock) {
            if (!subtitleEnabled || activeMode != ActiveSubtitleMode.LIBASS || assHandle == 0L) {
                return UvuLibAssBridge.RENDER_UNCHANGED
            }
            val effectivePts = (videoPtsMs - subtitleDelayMs).coerceAtLeast(0L)
            lastAssPositionMs = effectivePts
            val res = UvuLibAssBridge.prepareGlAtlas(assHandle, effectivePts, hdrDimmer, outMeta)
            drainAssLogsLocked()
            return res
        }
    }

    fun copyAssGlAtlas(outQuads: IntArray, dstAtlas: ByteBuffer): Boolean = synchronized(lock) {
        assHandle != 0L && UvuLibAssBridge.copyGlAtlas(assHandle, outQuads, dstAtlas)
    }

    /**
     * 查询当前时刻 PGS 或 VobSub 位图字幕帧（主线程安全，纯内存 O(log N) 查询，绝不触发网络 I/O）。
     * 若外挂 `.sup`/`.sub` 需要预读下一批字幕段，自动合并派发至后台 `uvu-sub-io` 线程并在就绪后刷新 `contentVersion`。
     */
    fun renderBitmapSubtitleFrame(videoPtsMs: Long): BitmapSubtitleFrame? {
        val mode = synchronized(lock) {
            if (!subtitleEnabled) return null
            activeMode
        }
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
        latestPrefetchPtsMs.set(targetPtsMs)
        if (!externalPrefetchScheduled.compareAndSet(false, true)) return
        val gen = externalIoGen.get()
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
                        synchronized(lock) { bumpContentVersionLocked() }
                    }
                } catch (_: Throwable) {
                    // 网络异常或已切轨时安全忽略
                } finally {
                    externalPrefetchScheduled.set(false)
                }
            }
        }.onFailure {
            externalPrefetchScheduled.set(false)
        }
    }

    override fun close() {
        externalIoGen.incrementAndGet()
        externalSeekPending = false
        externalPrefetchScheduled.set(false)
        runCatching { externalIoExecutor.shutdownNow() }
        synchronized(lock) {
            externalTracks.clear()
            embeddedFonts.clear()
            pgsRenderer.close()
            vobsubRenderer.close()
            if (assHandle != 0L) {
                drainAssLogsLocked()
                UvuLibAssBridge.destroy(assHandle)
                assHandle = 0L
            }
            activeMode = ActiveSubtitleMode.NONE
        }
    }

    // ==================== Private Helpers ====================

    private fun openExternalSource(entry: ExternalTrackEntry): Boolean {
        val src = entry.source
        val ext = entry.ext
        return when (ext) {
            "sup" -> {
                val byteSource = openByteSource(src.localPath, src.byteSourceFactory) ?: return false
                synchronized(lock) {
                    pgsRenderer.attachExternalSup(byteSource)
                    activeMode = ActiveSubtitleMode.PGS
                }
                true
            }
            "idx" -> {
                val idxBytes = readSmallFileBytes(src.localPath, src.byteSourceFactory, maxBytes = 4 * 1024 * 1024)
                    ?: return false
                val subPath = src.companionLocalPath ?: src.localPath?.let { p ->
                    p.substringBeforeLast('.') + ".sub"
                }?.takeIf { File(it).isFile }
                val subSource = openByteSource(subPath, src.companionByteSourceFactory) ?: return false
                val idxText = SrtToAssConverter.decodeTextBytes(idxBytes)
                synchronized(lock) {
                    vobsubRenderer.openExternal(idxText, subSource)
                    activeMode = ActiveSubtitleMode.VOBSUB
                }
                true
            }
            "ass", "ssa" -> {
                val raw = readSmallFileBytes(src.localPath, src.byteSourceFactory, maxBytes = 32 * 1024 * 1024)
                    ?: return false
                val decodedUtf8 = SrtToAssConverter.decodeTextBytes(raw).toByteArray(StandardCharsets.UTF_8)
                synchronized(lock) {
                    val h = ensureAssHandleLocked() ?: return false
                    if (!UvuLibAssBridge.openMemoryTrack(h, decodedUtf8)) return false
                    activeMode = ActiveSubtitleMode.LIBASS
                }
                true
            }
            "srt", "vtt" -> {
                val raw = readSmallFileBytes(src.localPath, src.byteSourceFactory, maxBytes = 16 * 1024 * 1024)
                    ?: return false
                val text = SrtToAssConverter.decodeTextBytes(raw)
                val assScript = SrtToAssConverter.convertFullScript(text, styleConfig).toByteArray(StandardCharsets.UTF_8)
                synchronized(lock) {
                    val h = ensureAssHandleLocked() ?: return false
                    if (!UvuLibAssBridge.openMemoryTrack(h, assScript)) return false
                    activeMode = ActiveSubtitleMode.LIBASS
                }
                true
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
        val mkvFontCache = MkvFontLoader.diskCacheDir(context)
        val cfgFile = UvuLibAssBridge.ensureFontConfigFile(context, extraFontDirs = listOf(mkvFontCache))
        fontConfigPath = cfgFile.absolutePath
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
        val mode = when (config.styleOverride.lowercase()) {
            "force", "yes" -> UvuLibAssBridge.OVERRIDE_MODE_FORCE
            "scale" -> UvuLibAssBridge.OVERRIDE_MODE_SCALE
            else -> UvuLibAssBridge.OVERRIDE_MODE_NO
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
