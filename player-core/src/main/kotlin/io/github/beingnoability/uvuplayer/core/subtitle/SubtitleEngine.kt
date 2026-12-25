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
        private const val ASS_FLUSH_SEEK_THRESHOLD_MS = 60_000L

        /** 动态裁剪窗口：大额正字幕偏移下防止未展示字幕被 `ass_configure_prune` 提前裁切。 */
        internal fun computeAssPruneDelayMs(subtitleDelayMs: Long): Long =
            maxOf(60_000L, maxOf(0L, subtitleDelayMs) + 15_000L)

        /** 将 `mpv` 语义 `sub-pos` (`100`=贴底, `0`=贴顶) 反转映射为 `libass` `ass_set_line_position` (`0`=贴底, `100`=贴顶)。 */
        internal fun subPosToLibAssLinePosition(subPos: Int): Double =
            (100.0 - subPos.coerceIn(0, 100)).coerceIn(0.0, 100.0)

        /** 解析 MP4 `tx3g` 原始样本（2 字节大端长度前缀 + UTF-8/UTF-16BE 正文，空样本返回 null）。 */
        internal fun parseTx3gSample(data: ByteArray, length: Int): String? {
            if (length < 2 || data.size < 2) return null
            val textLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
            if (textLen <= 0) return null
            val available = minOf(textLen, length - 2, data.size - 2)
            if (available <= 0) return null
            val payload = data.copyOfRange(2, 2 + available)
            val decoded = SrtToAssConverter.decodeTextBytes(payload)
                .trimEnd('\u0000', '\r', '\n')
                .trim()
            return decoded.takeIf { it.isNotEmpty() }
        }

        internal fun resolveSourceExtension(source: ExternalSubtitleSource): String =
            io.github.beingnoability.uvuplayer.core.media.SubtitleFormatSniffer
                .normalizeSafeExtension(source.formatExtension, requireKnownSubtitle = true)
                ?: io.github.beingnoability.uvuplayer.core.media.SubtitleFormatSniffer.extractKnownSubtitleExtension(source.localPath)
                ?: io.github.beingnoability.uvuplayer.core.media.SubtitleFormatSniffer.extractKnownSubtitleExtension(source.displayName)
                ?: source.localPath?.substringAfterLast('.', "")?.lowercase().orEmpty().ifEmpty {
                    source.displayName.substringAfterLast('.', "").lowercase()
                }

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
        val displayTitle: String = source.displayName,
        val vobsubTrackIndex: Int? = null,
        val vobsubLang: String? = null,
    )

    private val lock = ReentrantLock()
    private val mediaGeneration = AtomicLong(0L)
    private val nextExternalTrackId = AtomicInteger(EXTERNAL_TRACK_ID_BASE)
    private val externalTracks = LinkedHashMap<Int, ExternalTrackEntry>()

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

    val hasSecondaryAss: Boolean
        get() = secondaryAssActive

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
        if (expectedMediaGeneration != null && mediaGeneration.get() != expectedMediaGeneration) {
            return null
        }
        val ext = resolveSourceExtension(source)
        val entriesToRegister = if (ext == "idx") {
            val idxBytes = readSmallFileBytes(source.localPath, source.byteSourceFactory, maxBytes = 4 * 1024 * 1024)
            val parsedTracks = idxBytes?.let { raw ->
                VobsubSubtitleRenderer.parseIdx(
                    SrtToAssConverter.decodeTextBytes(raw, languageHint = source.displayName),
                ).tracks.filter { it.cues.isNotEmpty() }
            }.orEmpty()
            if (parsedTracks.size > 1) {
                parsedTracks.map { t ->
                    val langSuffix = t.lang?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                    ExternalTrackEntry(
                        trackId = nextExternalTrackId.getAndIncrement(),
                        source = source,
                        ext = ext,
                        displayTitle = "${source.displayName} (#${t.index}$langSuffix)",
                        vobsubTrackIndex = t.index,
                        vobsubLang = t.lang,
                    )
                }
            } else {
                val single = parsedTracks.firstOrNull()
                listOf(
                    ExternalTrackEntry(
                        trackId = nextExternalTrackId.getAndIncrement(),
                        source = source,
                        ext = ext,
                        displayTitle = source.displayName,
                        vobsubTrackIndex = single?.index,
                        vobsubLang = single?.lang,
                    ),
                )
            }
        } else {
            listOf(ExternalTrackEntry(nextExternalTrackId.getAndIncrement(), source, ext))
        }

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
        if (selectImmediately) {
            if (!selectExternalTrack(primaryEntry.trackId)) {
                lock.withLock {
                    entriesToRegister.forEach { entry ->
                        if (externalTracks[entry.trackId] === entry) externalTracks.remove(entry.trackId)
                    }
                }
                return null
            }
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
                if (assHandle != 0L) {
                    UvuLibAssBridge.clearSecondaryTrack(assHandle)
                }
                bumpContentVersionLocked()
            }
            return true
        }
        val ext = resolveSourceExtension(source)
        if (ext !in setOf("srt", "vtt", "ass", "ssa")) return false
        val raw = readSmallFileBytes(source.localPath, source.byteSourceFactory, maxBytes = 16 * 1024 * 1024)
            ?: return false
        if (secondarySelectionGen.get() != gen) return false
        val decoded = SrtToAssConverter.decodeTextBytes(raw, languageHint = source.displayName)
        val isPlainText = ext == "srt" || ext == "vtt"
        val currentStyle = styleConfig
        val scriptUtf8 = if (isPlainText) {
            val secStyle = currentStyle.copy(scale = (currentStyle.scale * currentStyle.secondaryScale).coerceIn(0.4f, 2.5f))
            SrtToAssConverter.convertFullScript(decoded, secStyle).toByteArray(StandardCharsets.UTF_8)
        } else {
            decoded.toByteArray(StandardCharsets.UTF_8)
        }
        val preWarmedCfg = runCatching {
            UvuLibAssBridge.ensureFontConfigFile(context, extraFontDirsFor(currentStyle)).absolutePath
        }.getOrNull()

        return lock.withLock {
            if (secondarySelectionGen.get() != gen) return@withLock false
            if (preWarmedCfg != null) fontConfigPath = preWarmedCfg
            val h = ensureAssHandleLocked() ?: return@withLock false
            if (!UvuLibAssBridge.openSecondaryMemoryTrack(h, scriptUtf8)) return@withLock false
            secondaryAssActive = true
            applySecondaryStyleLocked(h, styleConfig)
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

    /** 注入 MKV 内嵌字体（[MkvFontLoader] 异步调用）。 */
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
        // 预先在锁外确保 fonts.conf 已落盘（含用户导入字体目录），再进锁刷新；UI 渲染线程用 tryLock 避免主线程卡帧
        val cfgPath = runCatching {
            UvuLibAssBridge.ensureFontConfigFile(context, extraFontDirsFor(styleConfig)).absolutePath
        }.getOrNull()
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
        val updatedCfgPath = if (fontChanged) {
            runCatching {
                UvuLibAssBridge.ensureFontConfigFile(context, extraFontDirsFor(config)).absolutePath
            }.getOrNull()
        } else {
            null
        }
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
                applyStyleLocked(assHandle, config)
                applySecondaryStyleLocked(assHandle, config)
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
        val lowerMime = mimeType.lowercase()
        val preWarmedCfg = if (lowerMime in setOf(
                "text/x-ssa",
                "text/x-ass",
                "application/x-subrip",
                "text/vtt",
                "application/x-quicktime-tx3g",
            )
        ) {
            runCatching {
                UvuLibAssBridge.ensureFontConfigFile(context, extraFontDirsFor(styleConfig)).absolutePath
            }.getOrNull()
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
                    val ok = UvuLibAssBridge.openStreamingTrack(h, codecPrivate, computeAssPruneDelayMs(subtitleDelayMs))
                    if (ok) {
                        applyStyleLocked(h, styleConfig)
                        setActiveModeLocked(ActiveSubtitleMode.LIBASS)
                        bumpContentVersionLocked()
                    }
                }
                "application/x-subrip", "text/vtt", "application/x-quicktime-tx3g" -> {
                    pgsRenderer.close()
                    vobsubRenderer.close()
                    isConvertedPlainText = true
                    val h = ensureAssHandleLocked() ?: return
                    val header = SrtToAssConverter.buildAssHeader(styleConfig).toByteArray(StandardCharsets.UTF_8)
                    if (UvuLibAssBridge.openStreamingTrack(h, header, computeAssPruneDelayMs(subtitleDelayMs))) {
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
                "application/x-quicktime-tx3g" -> {
                    if (assHandle == 0L) return
                    val text = parseTx3gSample(data, length) ?: return
                    val assText = SrtToAssConverter.convertCueTextToAss(text)
                    if (assText.isEmpty()) return
                    val clampedPts = ptsMs.coerceAtLeast(0L)
                    val ro = (((clampedPts * 31L) xor assText.hashCode().toLong()).toInt() and 0x7FFFFFFF)
                    val chunk = "$ro,0,Default,,0,0,0,,$assText".toByteArray(StandardCharsets.UTF_8)
                    UvuLibAssBridge.processChunk(assHandle, chunk, clampedPts, 4_000L)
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
                val idxText = SrtToAssConverter.decodeTextBytes(idxBytes, languageHint = src.displayName)
                var committed = false
                lock.withLock {
                    if (commitExternalSelectionLocked(entry, expectedSelectionGen)) {
                        pgsRenderer.close()
                        if (assHandle != 0L) UvuLibAssBridge.clearTrack(assHandle)
                        fallbackCueLines = emptyList()
                        isConvertedPlainText = false
                        vobsubRenderer.openExternal(
                            idxText = idxText,
                            subByteSource = subSource,
                            requestedTrackIndex = entry.vobsubTrackIndex,
                        )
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
                val decodedUtf8 = SrtToAssConverter.decodeTextBytes(raw, languageHint = src.displayName)
                    .toByteArray(StandardCharsets.UTF_8)
                val preWarmedCfg = runCatching {
                    UvuLibAssBridge.ensureFontConfigFile(context, extraFontDirsFor(styleConfig)).absolutePath
                }.getOrNull()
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
                val text = SrtToAssConverter.decodeTextBytes(raw, languageHint = src.displayName)
                val assScript = SrtToAssConverter.convertFullScript(text, styleConfig).toByteArray(StandardCharsets.UTF_8)
                val preWarmedCfg = runCatching {
                    UvuLibAssBridge.ensureFontConfigFile(context, extraFontDirsFor(styleConfig)).absolutePath
                }.getOrNull()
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

    private fun extraFontDirsFor(config: SubtitleStyleConfig): List<File> =
        config.fontDir?.takeIf { it.isNotBlank() }?.let { listOf(File(it)) } ?: emptyList()

    private fun ensureAssHandleLocked(): Long? {
        if (assHandle != 0L) return assHandle
        // 严禁将每集子集化的 MKV 字体目录写入全局 fonts.conf（避免跨集字体污染产生豆腐块 □□□ 与频繁 Fontconfig 重扫）；
        // 内嵌字体统一通过 per-episode 内存 ass_add_font / ass_clear_fonts 精准隔离。
        if (fontConfigPath == null) {
            fontConfigPath = UvuLibAssBridge.ensureFontConfigFile(context, extraFontDirsFor(styleConfig)).absolutePath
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

        // 注入 libass 初始化前暂存的 MKV 内嵌字体，随后立即清空 Java 堆字节副本
        if (pendingEmbeddedFonts.isNotEmpty()) {
            pendingEmbeddedFonts.forEach { (name, data) ->
                UvuLibAssBridge.addFont(handle, name, data)
            }
            pendingEmbeddedFonts.clear()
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
        applySecondaryStyleLocked(handle, styleConfig)
        return handle
    }

    private fun applyStyleLocked(handle: Long, config: SubtitleStyleConfig) {
        val rawMode = when (config.styleOverride.lowercase()) {
            "force" -> UvuLibAssBridge.OVERRIDE_MODE_FORCE
            "scale" -> UvuLibAssBridge.OVERRIDE_MODE_SCALE
            else -> UvuLibAssBridge.OVERRIDE_MODE_NO
        }
        // 纯文本 SRT/VTT/tx3g 转换轨始终以 FORCE 模式响应用户的实时字号/颜色/底框/描边/粗体/字体滑块
        val mode = if (isConvertedPlainText) {
            UvuLibAssBridge.OVERRIDE_MODE_FORCE
        } else {
            rawMode
        }
        val primaryArgb = parseColorHexToArgb(config.color, defaultArgb = 0xFFFFFFFF.toInt())
        val useBox = config.backgroundBox
        // ASS v4+ BorderStyle=3 使用 OutlineColour 作为底框背景（绝不可遗留 0xFF000000 纯黑实心条）
        val outlineColorArgb = if (useBox) 0x99000000.toInt() else 0xFF000000.toInt()
        val backColorArgb = 0x99000000.toInt()
        val outlineVal = if (useBox) 3.5 else config.borderSize.toDouble().coerceIn(0.0, 6.0)
        val shadowVal = if (useBox) 0.0 else 0.8
        val borderStyle = if (useBox) 3 else 1
        UvuLibAssBridge.setStyleOverride(
            handle = handle,
            mode = mode,
            fontScale = config.scale.toDouble().coerceIn(0.4, 2.5),
            fontName = config.font.takeIf { it.isNotBlank() },
            fontSize = 20.0,
            primaryColorAssRgba = UvuLibAssBridge.argbToLibAssColor(primaryArgb),
            outlineColorAssRgba = UvuLibAssBridge.argbToLibAssColor(outlineColorArgb),
            backColorAssRgba = UvuLibAssBridge.argbToLibAssColor(backColorArgb),
            bold = config.bold,
            outline = outlineVal,
            shadow = shadowVal,
            borderStyle = borderStyle,
            marginV = 24,
            linePosition = subPosToLibAssLinePosition(config.position),
        )
    }

    private fun applySecondaryStyleLocked(handle: Long, config: SubtitleStyleConfig) {
        val primaryArgb = parseColorHexToArgb(config.color, defaultArgb = 0xFFFFFFFF.toInt())
        val useBox = config.backgroundBox
        val outlineColorArgb = if (useBox) 0x99000000.toInt() else 0xFF000000.toInt()
        val backColorArgb = 0x99000000.toInt()
        val outlineVal = if (useBox) 3.5 else config.borderSize.toDouble().coerceIn(0.0, 6.0)
        val shadowVal = if (useBox) 0.0 else 0.8
        val borderStyle = if (useBox) 3 else 1
        UvuLibAssBridge.setSecondaryStyleOverride(
            handle = handle,
            mode = UvuLibAssBridge.OVERRIDE_MODE_FORCE,
            fontScale = (config.scale * config.secondaryScale).toDouble().coerceIn(0.35, 2.5),
            fontName = config.font.takeIf { it.isNotBlank() },
            fontSize = 20.0,
            primaryColorAssRgba = UvuLibAssBridge.argbToLibAssColor(primaryArgb),
            outlineColorAssRgba = UvuLibAssBridge.argbToLibAssColor(outlineColorArgb),
            backColorAssRgba = UvuLibAssBridge.argbToLibAssColor(backColorArgb),
            bold = config.bold,
            outline = outlineVal,
            shadow = shadowVal,
            borderStyle = borderStyle,
            marginV = 24,
            linePosition = subPosToLibAssLinePosition(config.secondaryPosition),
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
