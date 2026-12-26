package io.github.beingnoability.uvuplayer.core.player

import android.content.Context
import dev.jdtech.mpv.MPVLib
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.platform.LogLevel
import kotlin.math.ln
import kotlin.math.roundToInt

internal sealed interface MpvEndFileOutcome {
    data object Ignore : MpvEndFileOutcome
    data object AbortAwaitingLoad : MpvEndFileOutcome
    data class Error(val message: String) : MpvEndFileOutcome
    data object Ended : MpvEndFileOutcome
}

/**
 * 仅供 [MpvEngineActor] 在 `mpv-actor` 单线程循环内调用的属性读取与样式/画面配置工具：
 * 绝不缓存或对外泄漏 [NativeMpv] 句柄，严格保证全部原生调用独占 actor 线程。
 */
internal object MpvActorTrackAndInfoReader {

    fun initializeNativeInstance(
        mpv: NativeMpv,
        config: PlayerConfig,
        profile: MpvLaunchProfile,
        isConstrainedMemory: Boolean,
        sink: NativeMpvEventSink,
        logger: AppLogger?,
    ) {
        // 严格顺序：紧跟 create() 之后、任何 setOptionString() 与 init() 之前立即设置日志级别。
        val effectiveLogLevel = MpvConfigSpec.resolveLogLevel(config.enableLogs, config.logLevel)
        val logRc = runCatching { mpv.requestLogMessages(effectiveLogLevel) }.getOrDefault(-1)
        if (logRc != 0 && config.enableLogs) {
            logger?.appEvent("MpvActor", "requestLogMessages failed (rc=$logRc)", LogLevel.WARN)
        }
        val options = MpvConfigSpec.initOptions(config, profile, isConstrainedMemory)
        for ((k, v) in options) {
            runCatching { mpv.setOptionString(k, v) }
        }
        mpv.init()
        mpv.attachBridges(sink)
        observeCoreProperties(mpv)
    }

    fun applyRuntimeConfig(
        ready: EnginePhase.Ready,
        config: PlayerConfig,
        isConstrainedMemory: Boolean,
        logger: AppLogger?,
    ) {
        if (ready.config.enableLogs != config.enableLogs || ready.config.logLevel != config.logLevel) {
            val effectiveLogLevel = MpvConfigSpec.resolveLogLevel(config.enableLogs, config.logLevel)
            val logRc = runCatching { ready.mpv.requestLogMessages(effectiveLogLevel) }.getOrDefault(-1)
            if (logRc != 0 && config.enableLogs) {
                logger?.appEvent("MpvActor", "runtime requestLogMessages failed (rc=$logRc)", LogLevel.WARN)
            }
        }
        val props = MpvConfigSpec.runtimeProperties(config, ready.config, isConstrainedMemory, ready.profile)
        for ((k, v) in props) {
            runCatching { ready.mpv.setPropertyString(k, v) }
        }
        if (ready.config.subtitleBold != config.subtitleBold) {
            runCatching { ready.mpv.setPropertyBoolean("sub-bold", config.subtitleBold) }
        }
    }

    fun dispatchLoadFile(
        mpv: NativeMpv,
        url: String,
        orderedChaptersPlaylistPath: String?,
        onBeforeCommand: () -> Unit,
    ) {
        runCatching { mpv.setPropertyString("vid", "auto") }
        mpv.setPropertyString("secondary-sid", "no")
        mpv.setPropertyDouble("sub-delay", 0.0)
        mpv.setPropertyDouble("audio-delay", 0.0)
        if (!orderedChaptersPlaylistPath.isNullOrBlank()) {
            mpv.setPropertyString("ordered-chapters", "yes")
            mpv.setPropertyString("ordered-chapters-files", orderedChaptersPlaylistPath)
            mpv.setPropertyString("access-references", "yes")
        } else {
            mpv.setPropertyString("ordered-chapters-files", "")
        }
        val isHttpStream = url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true)
        runCatching {
            mpv.setPropertyString(
                "stream-lavf-o",
                if (isHttpStream) "reconnect=1,reconnect_streamed=1,reconnect_on_network_error=1,reconnect_delay_max=4" else "",
            )
        }
        mpv.setPropertyBoolean("pause", true)
        onBeforeCommand()
        mpv.command(arrayOf("loadfile", url, "replace"))
    }

    fun dispatchExternalMediaCommand(
        mpv: NativeMpv,
        commandName: String,
        pathOrUrl: String,
        title: String?,
        select: Boolean,
    ) {
        val mode = if (select) "select" else "auto"
        val args = if (!title.isNullOrBlank()) {
            arrayOf(commandName, pathOrUrl, mode, title)
        } else {
            arrayOf(commandName, pathOrUrl, mode)
        }
        runCatching { mpv.command(args) }
    }

    fun resolveEndFileOutcome(
        ready: EnginePhase.Ready,
        reason: Int,
        error: Int,
        released: Boolean,
        shouldPublishTerminal: Boolean,
        androidContext: Context?,
    ): MpvEndFileOutcome {
        // 1. 播放列表/重定向由 mpv 自动切向下一条目，绝不可扣减 nativeFileSlots 槽位计数
        if (reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_REDIRECT) return MpvEndFileOutcome.Ignore
        // 2. 吸收换源/切集主动替换触发的旧文件结束事件
        if (ready.nativeFileSlots.onEndFile()) return MpvEndFileOutcome.Ignore

        val active = ready.activeLoad
        // 2b. 若新集处于 prepareAsyncLoad() 占位期尚未向 native 派发 loadfile，吸收上一集残余关闭事件
        if (active != null && !active.nativeDispatched) return MpvEndFileOutcome.Ignore
        // 3. 显式停止/退出：不误报错误或播完，但若仍在等待首帧启动必须解除挂起
        if (reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_STOP ||
            reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_QUIT
        ) {
            return if (active != null && active.awaitingFileLoad) {
                MpvEndFileOutcome.AbortAwaitingLoad
            } else {
                MpvEndFileOutcome.Ignore
            }
        }
        // 4. 结构化错误回调（即使 requestLogMessages("no") 静默也能准确报告原因）
        val isStructuredError = reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR || error < 0
        val err = if (isStructuredError) {
            active?.recentMpvLoadError?.trim()?.takeIf { it.isNotEmpty() }
                ?: describeMpvErrorCode(error, androidContext)
        } else {
            resolveMpvEndFileError(
                recentLoadError = active?.recentMpvLoadError,
                awaitingFileLoad = active?.awaitingFileLoad == true,
                replacingFile = false,
                released = released,
                context = androidContext,
            )
        }
        return when {
            err != null -> MpvEndFileOutcome.Error(err)
            shouldPublishTerminal -> MpvEndFileOutcome.Ended
            else -> MpvEndFileOutcome.Ignore
        }
    }

    fun observeCoreProperties(mpv: NativeMpv) {
        mpv.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("eof-reached", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("speed", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("volume", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("mute", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("track-list/count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        mpv.observeProperty("chapter-list/count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        mpv.observeProperty("hwdec-current", MPVLib.MpvFormat.MPV_FORMAT_STRING)
        mpv.observeProperty("video-params/w", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        mpv.observeProperty("video-params/h", MPVLib.MpvFormat.MPV_FORMAT_INT64)
    }

    fun toSubtitleStyleConfig(config: PlayerConfig, hdrBrightness: Float): SubtitleStyleConfig = SubtitleStyleConfig(
        font = config.subtitleFont,
        fontDir = config.subtitleFontDir,
        scale = config.subtitleScale,
        color = config.subtitleColor,
        borderSize = config.subtitleBorderSize,
        bold = config.subtitleBold,
        styleOverride = config.subtitleStyleOverride,
        hdrBrightness = hdrBrightness,
        position = config.subtitlePosition,
        backgroundBox = config.subtitleBackgroundBox,
        secondaryPosition = config.secondarySubtitlePosition,
        secondaryScale = config.secondarySubtitleScale,
    )

    fun applyStereoDownmixProperties(
        mpv: NativeMpv,
        mode: io.github.beingnoability.uvuplayer.domain.StereoDownmixMode,
    ) {
        val isOff = mode == io.github.beingnoability.uvuplayer.domain.StereoDownmixMode.OFF
        runCatching { mpv.setPropertyString("audio-channels", MpvConfigSpec.resolveAudioChannelsOption(mode)) }
        runCatching { mpv.setPropertyString("audio-normalize-downmix", if (isOff) "no" else "yes") }
        runCatching { mpv.setPropertyString("audio-swresample-o", MpvConfigSpec.resolveAudioSwresampleOption(mode)) }
    }

    /**
     * 仅挂载 Android `libmpv` 原生内置的 `scaletempo2` 变速保调滤镜；
     * 因预编译 `libavfilter.so` 启用了 `--disable-filters`（无 `pan`/`dynaudnorm`），绝不写入 `lavfi=[...]`，
     * 避免触发音频滤镜图构建失败而静音。
     */
    fun rebuildAudioFilters(
        mpv: NativeMpv,
        config: PlayerConfig,
        scaletempoActive: Boolean,
    ) {
        val filters = if (scaletempoActive) {
            "scaletempo2=min-speed=${config.minSpeed}:max-speed=${config.maxSpeed}"
        } else {
            ""
        }
        runCatching { mpv.setPropertyString("af", filters) }
    }

    fun readLiveStats(mpv: NativeMpv): LivePlaybackStats = LivePlaybackStats(
        fps = runCatching { mpv.getPropertyDouble("estimated-vf-fps") }.getOrNull(),
        droppedFrames = runCatching { mpv.getPropertyInt("frame-drop-count") }.getOrNull(),
        avSyncMs = runCatching { mpv.getPropertyDouble("avsync")?.times(1000.0) }.getOrNull(),
        cacheSeconds = runCatching { mpv.getPropertyDouble("demuxer-cache-duration") }.getOrNull(),
        cacheUsedBytes = runCatching { mpv.getPropertyInt("demuxer-cache-state/fw-bytes")?.toLong() }.getOrNull(),
    )

    fun readMediaInfo(
        ready: EnginePhase.Ready,
        existingHdr: HdrInfo?,
        fallbackDurationMs: Long,
    ): MediaInfo {
        val mpv = ready.mpv
        val w = runCatching { mpv.getPropertyInt("video-params/w") }.getOrNull() ?: 0
        val h = runCatching { mpv.getPropertyInt("video-params/h") }.getOrNull() ?: 0
        val fps = runCatching {
            mpv.getPropertyDouble("container-fps") ?: mpv.getPropertyDouble("estimated-vf-fps")
        }.getOrNull() ?: 0.0
        val dur = runCatching { mpv.getPropertyDouble("duration")?.times(1000.0)?.toLong() }.getOrNull()
            ?: fallbackDurationMs
        val hwdec = runCatching { mpv.getPropertyString("hwdec-current") }.getOrNull()
        val vCodec = runCatching { mpv.getPropertyString("video-codec") }.getOrNull()
        val aCodec = runCatching { mpv.getPropertyString("audio-codec-name") }.getOrNull()
        val gamma = runCatching { mpv.getPropertyString("video-params/gamma") }.getOrNull()
        val primaries = runCatching { mpv.getPropertyString("video-params/primaries") }.getOrNull()
        val colormatrix = runCatching { mpv.getPropertyString("video-params/colormatrix") }.getOrNull()
        val rotation = runCatching { mpv.getPropertyInt("video-params/rotate") }.getOrNull() ?: 0
        val sar = runCatching { mpv.getPropertyDouble("video-params/par")?.toFloat() }.getOrNull() ?: 1.0f

        val hdr = resolveUpdatedHdrInfo(
            gamma = gamma,
            primaries = primaries,
            maxCll = 0.0,
            existing = existingHdr,
            colormatrix = colormatrix,
        )
        val voName = if (ready.profile == MpvLaunchProfile.DV5_TONEMAP) "gpu-next" else "gpu"
        val isHw = !hwdec.isNullOrBlank() && hwdec != "no"
        val audioFmt = runCatching { mpv.getPropertyString("audio-params/format") }.getOrNull().orEmpty()
        val isSpdif = audioFmt.startsWith("spdif", ignoreCase = true)

        return MediaInfo(
            title = runCatching { mpv.getPropertyString("media-title") }.getOrNull(),
            filePath = ready.activeLoad?.url,
            containerFormat = runCatching { mpv.getPropertyString("file-format") }.getOrNull(),
            videoCodec = vCodec,
            audioCodec = aCodec,
            width = w,
            height = h,
            fps = fps,
            videoBitrate = runCatching { mpv.getPropertyDouble("video-bitrate")?.toInt() }.getOrNull() ?: 0,
            audioBitrate = runCatching { mpv.getPropertyDouble("audio-bitrate")?.toInt() }.getOrNull() ?: 0,
            audioSampleRate = runCatching { mpv.getPropertyInt("audio-params/samplerate") }.getOrNull() ?: 0,
            audioChannels = runCatching { mpv.getPropertyInt("audio-params/channel-count") }.getOrNull() ?: 0,
            durationMs = dur,
            hdrInfo = hdr,
            hwdecCurrent = hwdec,
            requestedHwdec = ready.config.hwdec,
            vo = voName,
            gpuApi = "opengl",
            rotation = rotation,
            pixelWidthHeightRatio = sar,
            engineKind = PlaybackEngineKind.MPV,
            decoderName = if (isHw) "mpv-$hwdec" else "mpv-sw ($vCodec)",
            isHardwareDecoded = isHw,
            audioPassthroughActive = isSpdif,
        )
    }

    fun emitDecoderDiagIfChanged(info: MediaInfo, lastDiagKey: String): String {
        if (!PlaybackDiagLog.isEnabled() || info.width <= 0 || info.height <= 0) return lastDiagKey
        val hdr = info.hdrInfo
        val hdrLabel = when {
            hdr?.colormatrix.equals("dolbyvision", ignoreCase = true) -> "dv5"
            hdr?.gamma == "pq" -> "hdr10"
            hdr?.gamma == "hlg" -> "hlg"
            else -> "sdr"
        }
        val diagKey = "${info.vo}|${info.hwdecCurrent}|${info.videoCodec}|${info.audioCodec}|${info.width}|${info.height}|$hdrLabel"
        if (diagKey == lastDiagKey) return lastDiagKey
        PlaybackDiagLog.decoder(
            DecoderDiagEvent(
                engine = PlaybackEngineKind.MPV,
                videoCodec = info.videoCodec,
                videoDecoder = if (info.isHardwareDecoded) "mpv-${info.hwdecCurrent}" else "mpv-sw",
                isHw = info.isHardwareDecoded,
                audioMode = "mpv_pcm",
                audioCodec = info.audioCodec,
                width = info.width,
                height = info.height,
                fps = info.fps,
                hdr = hdrLabel,
            ),
        )
        return diagKey
    }

    fun readTrackList(mpv: NativeMpv, activeSecondarySubId: Int?): TrackList? {
        val count = runCatching { mpv.getPropertyInt("track-list/count") }.getOrNull() ?: return null
        val primarySid = runCatching { mpv.getPropertyInt("sid") }.getOrNull()
        val videos = mutableListOf<TrackInfo>()
        val audios = mutableListOf<TrackInfo>()
        val subs = mutableListOf<TrackInfo>()
        for (i in 0 until count.coerceAtMost(128)) {
            val typeStr = runCatching { mpv.getPropertyString("track-list/$i/type") }.getOrNull() ?: continue
            val id = runCatching { mpv.getPropertyInt("track-list/$i/id") }.getOrNull() ?: continue
            if (typeStr == "sub" && activeSecondarySubId != null && id == activeSecondarySubId) continue
            val title = runCatching { mpv.getPropertyString("track-list/$i/title") }.getOrNull()
            val lang = runCatching { mpv.getPropertyString("track-list/$i/lang") }.getOrNull()
            val codec = runCatching { mpv.getPropertyString("track-list/$i/codec") }.getOrNull()
            val external = runCatching { mpv.getPropertyBoolean("track-list/$i/external") }.getOrNull() == true
            val rawSelected = runCatching { mpv.getPropertyBoolean("track-list/$i/selected") }.getOrNull() == true
            val selected = if (typeStr == "sub" && primarySid != null) (id == primarySid) else rawSelected
            when (typeStr) {
                "video" -> videos += TrackInfo(id, TrackType.VIDEO, title, lang, codec, external, selected)
                "audio" -> audios += TrackInfo(id, TrackType.AUDIO, title, lang, codec, external, selected)
                "sub" -> subs += TrackInfo(id, TrackType.SUBTITLE, title, lang, codec, external, selected)
            }
        }
        return TrackList(video = videos, audio = audios, subtitle = subs)
    }

    fun collectSubTrackIds(mpv: NativeMpv): List<Int> {
        val count = runCatching { mpv.getPropertyInt("track-list/count") }.getOrNull() ?: return emptyList()
        val ids = ArrayList<Int>()
        for (i in 0 until count.coerceAtMost(128)) {
            if (runCatching { mpv.getPropertyString("track-list/$i/type") }.getOrNull() == "sub") {
                runCatching { mpv.getPropertyInt("track-list/$i/id") }.getOrNull()?.let { ids += it }
            }
        }
        return ids
    }

    fun readChapters(mpv: NativeMpv, androidContext: Context?): List<ChapterInfo>? {
        val count = runCatching { mpv.getPropertyInt("chapter-list/count") }.getOrNull() ?: return null
        val list = ArrayList<ChapterInfo>(count.coerceAtMost(256))
        for (i in 0 until count.coerceAtMost(256)) {
            val chapterNumber = i + 1
            val title = runCatching { mpv.getPropertyString("chapter-list/$i/title") }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: androidContext?.localizedStringOrFallback(
                    R.string.player_chapter_default,
                    "Chapter $chapterNumber",
                    chapterNumber,
                )
                ?: "Chapter $chapterNumber"
            val timeSec = runCatching { mpv.getPropertyDouble("chapter-list/$i/time") }.getOrNull() ?: 0.0
            list += ChapterInfo(index = i, title = title, timeMs = (timeSec * 1000.0).toLong().coerceAtLeast(0L))
        }
        return list
    }

    fun applySecondarySubtitle(
        mpv: NativeMpv,
        previousSecondarySubId: Int?,
        pathOrUrl: String?,
        title: String?,
        style: SubtitleStyleConfig,
    ): Int? {
        previousSecondarySubId?.let { prevId ->
            runCatching { mpv.setPropertyString("secondary-sid", "no") }
            runCatching { mpv.command(arrayOf("sub-remove", prevId.toString())) }
        }
        if (pathOrUrl.isNullOrBlank()) {
            runCatching { mpv.setPropertyString("secondary-sid", "no") }
            return null
        }
        val existingSubIds = collectSubTrackIds(mpv)
        dispatchExternalMediaCommand(mpv, "sub-add", pathOrUrl, title, select = false)
        val updatedSubIds = collectSubTrackIds(mpv)
        val newSubId = updatedSubIds.lastOrNull { it !in existingSubIds } ?: updatedSubIds.lastOrNull()
        if (newSubId != null) {
            runCatching { mpv.setPropertyString("secondary-sid", newSubId.toString()) }
            runCatching {
                mpv.setPropertyString("secondary-sub-pos", style.secondaryPosition.coerceIn(0, 100).toString())
            }
            runCatching { mpv.setPropertyString("secondary-sub-ass-override", "force") }
        }
        return newSubId
    }

    fun applySubtitleStyle(mpv: NativeMpv, style: SubtitleStyleConfig, isHdr: Boolean) {
        runCatching {
            if (style.font.isNotBlank()) mpv.setPropertyString("sub-font", style.font)
            if (!style.fontDir.isNullOrBlank()) mpv.setPropertyString("sub-fonts-dir", style.fontDir)
            mpv.setPropertyString("sub-scale", style.scale.toString())
            mpv.setPropertyString("sub-color", style.color)
            mpv.setPropertyString("sub-border-size", style.borderSize.toString())
            mpv.setPropertyBoolean("sub-bold", style.bold)
            mpv.setPropertyString("sub-ass-override", style.styleOverride)
            mpv.setPropertyString("sub-pos", style.position.coerceIn(0, 100).toString())
            mpv.setPropertyString("secondary-sub-pos", style.secondaryPosition.coerceIn(0, 100).toString())
        }
        runCatching {
            mpv.setPropertyString("sub-border-style", if (style.backgroundBox) "opaque-box" else "outline-and-shadow")
        }
        runCatching {
            mpv.setPropertyString("sub-back-color", if (style.backgroundBox) "#99000000" else "#00000000")
        }
        applyHdrSubtitleDimming(mpv, isHdr, style)
    }

    fun applyHdrSubtitleDimming(mpv: NativeMpv, isHdr: Boolean, style: SubtitleStyleConfig) {
        val brightness = style.hdrBrightness.coerceIn(0.4f, 1.0f)
        if (!isHdr) {
            runCatching { mpv.setPropertyString("sub-hdr-peak", "auto") }
            runCatching { mpv.setPropertyString("sub-color", style.color) }
            runCatching { mpv.setPropertyString("sub-border-color", "#FF000000") }
            return
        }
        val peakNits = (brightness * 203.0).roundToInt().coerceIn(80, 203)
        runCatching { mpv.setPropertyString("sub-hdr-peak", peakNits.toString()) }
        val supported = runCatching { mpv.getPropertyString("sub-hdr-peak") }.getOrNull() != null
        if (!supported) {
            runCatching { mpv.setPropertyString("sub-color", scaleHexColorLuminance(style.color, brightness)) }
        }
    }

    fun applyVideoAspectMode(mpv: NativeMpv, mode: VideoAspectMode) {
        runCatching {
            mpv.setPropertyString("video-zoom", "0.000")
            when (mode) {
                VideoAspectMode.FIT -> {
                    mpv.setPropertyString("keepaspect", "yes")
                    mpv.setPropertyString("panscan", "0")
                    mpv.setPropertyString("video-aspect-override", "-1")
                }
                VideoAspectMode.FILL -> {
                    mpv.setPropertyString("keepaspect", "yes")
                    mpv.setPropertyString("panscan", "1")
                    mpv.setPropertyString("video-aspect-override", "-1")
                }
                VideoAspectMode.STRETCH -> {
                    mpv.setPropertyString("keepaspect", "no")
                    mpv.setPropertyString("panscan", "0")
                    mpv.setPropertyString("video-aspect-override", "-1")
                }
                VideoAspectMode.RATIO_16_9 -> {
                    mpv.setPropertyString("keepaspect", "yes")
                    mpv.setPropertyString("panscan", "0")
                    mpv.setPropertyString("video-aspect-override", "16:9")
                }
                VideoAspectMode.RATIO_4_3 -> {
                    mpv.setPropertyString("keepaspect", "yes")
                    mpv.setPropertyString("panscan", "0")
                    mpv.setPropertyString("video-aspect-override", "4:3")
                }
            }
        }
    }

    fun applyVideoZoom(mpv: NativeMpv, zoomFactor: Float): String {
        val clamped = zoomFactor.coerceIn(0.5f, 3.0f)
        val log2Zoom = ln(clamped.toDouble()) / ln(2.0)
        val formatted = "%.3f".format(java.util.Locale.US, log2Zoom)
        runCatching { mpv.setPropertyString("video-zoom", formatted) }
        return formatted
    }

    fun scaleHexColorLuminance(hex: String, factor: Float): String {
        val clean = hex.trim().removePrefix("#")
        val (a, r, g, b) = when (clean.length) {
            8 -> listOf(
                clean.substring(0, 2).toIntOrNull(16) ?: 255,
                clean.substring(2, 4).toIntOrNull(16) ?: 255,
                clean.substring(4, 6).toIntOrNull(16) ?: 255,
                clean.substring(6, 8).toIntOrNull(16) ?: 255,
            )
            6 -> listOf(
                255,
                clean.substring(0, 2).toIntOrNull(16) ?: 255,
                clean.substring(2, 4).toIntOrNull(16) ?: 255,
                clean.substring(4, 6).toIntOrNull(16) ?: 255,
            )
            else -> listOf(255, 255, 255, 255)
        }
        val f = factor.coerceIn(0.4f, 1.0f)
        val sr = (r * f).roundToInt().coerceIn(0, 255)
        val sg = (g * f).roundToInt().coerceIn(0, 255)
        val sb = (b * f).roundToInt().coerceIn(0, 255)
        return "#%02X%02X%02X%02X".format(a, sr, sg, sb)
    }

    fun applyObservedStateProperty(
        cur: PlayerState,
        name: String,
        value: Any?,
        awaitingFileLoad: Boolean,
    ): PlayerState? = when (name) {
        "pause" -> {
            val paused = value as? Boolean ?: return null
            val nextStatus = when {
                cur.status == PlaybackStatus.ERROR -> cur.status
                cur.status == PlaybackStatus.ENDED -> if (!paused) PlaybackStatus.PLAYING else PlaybackStatus.ENDED
                awaitingFileLoad -> PlaybackStatus.LOADING
                paused -> if (cur.status == PlaybackStatus.READY) PlaybackStatus.READY else PlaybackStatus.PAUSED
                else -> PlaybackStatus.PLAYING
            }
            val nextEof = if (cur.status == PlaybackStatus.ENDED && !paused) false else cur.eof
            cur.copy(status = nextStatus, paused = paused, eof = nextEof)
        }
        "eof-reached" -> {
            val eof = value as? Boolean ?: return null
            if (eof) {
                cur.copy(status = PlaybackStatus.ENDED, eof = true, paused = true, buffering = false)
            } else if (cur.eof || cur.status == PlaybackStatus.ENDED) {
                val restored = when {
                    cur.status == PlaybackStatus.ERROR -> cur.status
                    awaitingFileLoad -> PlaybackStatus.LOADING
                    cur.paused -> PlaybackStatus.PAUSED
                    else -> PlaybackStatus.PLAYING
                }
                cur.copy(status = restored, eof = false)
            } else {
                cur
            }
        }
        "paused-for-cache" -> (value as? Boolean)?.let { cur.copy(buffering = it) }
        "duration" -> (value as? Number)?.toDouble()?.takeIf { it > 0.0 }?.let {
            cur.copy(durationMs = (it * 1000.0).toLong())
        }
        "speed" -> (value as? Number)?.toFloat()?.let { cur.copy(rate = it) }
        "volume" -> (value as? Number)?.toInt()?.let { cur.copy(volume = it) }
        "mute" -> (value as? Boolean)?.let { cur.copy(muted = it) }
        else -> null
    }
}
