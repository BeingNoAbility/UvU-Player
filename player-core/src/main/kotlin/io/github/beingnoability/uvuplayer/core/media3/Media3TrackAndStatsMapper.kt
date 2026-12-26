package io.github.beingnoability.uvuplayer.core.media3

import android.content.Context
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.video.VideoRendererEventListener
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.core.player.DecoderDiagEvent
import io.github.beingnoability.uvuplayer.core.player.FrameClockAnchor
import io.github.beingnoability.uvuplayer.core.player.HdrInfo
import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.MpvLaunchProfile
import io.github.beingnoability.uvuplayer.core.player.PlaybackDiagLog
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngineKind
import io.github.beingnoability.uvuplayer.core.player.PlaybackMediaSource
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerConfig
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import io.github.beingnoability.uvuplayer.core.player.SubtitleStyleConfig
import io.github.beingnoability.uvuplayer.core.player.TrackInfo
import io.github.beingnoability.uvuplayer.core.player.TrackList
import io.github.beingnoability.uvuplayer.core.player.TrackType
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
import io.github.beingnoability.uvuplayer.core.subtitle.SubtitleEngine
import io.github.beingnoability.uvuplayer.platform.AndroidPlatformInfo
import io.github.beingnoability.uvuplayer.platform.DisplayHdrCapabilities
import java.io.FileNotFoundException
import kotlin.math.abs

@OptIn(UnstableApi::class)
internal class Media3PlaybackTelemetry {
    @Volatile var videoDecoderName: String? = null
    @Volatile var videoIsHw: Boolean = true
    @Volatile var audioDecoderName: String? = null
    @Volatile var audioPassthrough: Boolean = false
    @Volatile var lastDiagDecoderKey: String = ""
    @Volatile var audioCodecName: String? = null
    @Volatile var audioSampleRate: Int = 0
    @Volatile var audioChannels: Int = 0
    @Volatile var audioBitrate: Int = 0
    @Volatile var videoBitrate: Int = 0
    @Volatile var videoFps: Double = 0.0
    @Volatile var videoCodec: String? = null
    @Volatile var colorInfo: ColorInfo? = null
    @Volatile var dvProfile: Int? = null
    @Volatile var rotation: Int = 0
    @Volatile var sar: Float = 1.0f
    @Volatile var videoW: Int = 0
    @Volatile var videoH: Int = 0
    @Volatile var droppedFramesTotal: Int = 0
    @Volatile var smoothedAvSyncMs: Double? = null

    fun reset() {
        droppedFramesTotal = 0
        videoDecoderName = null
        videoIsHw = true
        videoCodec = null
        videoBitrate = 0
        videoFps = 0.0
        videoW = 0
        videoH = 0
        rotation = 0
        sar = 1.0f
        audioDecoderName = null
        audioCodecName = null
        audioPassthrough = false
        audioSampleRate = 0
        audioChannels = 0
        audioBitrate = 0
        colorInfo = null
        dvProfile = null
        lastDiagDecoderKey = ""
        smoothedAvSyncMs = null
    }

    fun clearAudioForPassthroughDowngrade() {
        audioPassthrough = false
        audioDecoderName = null
        lastDiagDecoderKey = ""
    }

    fun buildHdrInfo(): HdrInfo? {
        val ci = colorInfo
        val dvProf = dvProfile
        val transfer = ci?.colorTransfer ?: Format.NO_VALUE
        val isPq = transfer == C.COLOR_TRANSFER_ST2084
        val isHlg = transfer == C.COLOR_TRANSFER_HLG
        if (!isPq && !isHlg && dvProf == null) return null
        val gamma = when {
            isPq -> "pq"
            isHlg -> "hlg"
            else -> null
        }
        val primaries = when (ci?.colorSpace) {
            C.COLOR_SPACE_BT2020 -> "bt.2020"
            C.COLOR_SPACE_BT709 -> "bt.709"
            else -> null
        }
        return HdrInfo(
            isHDR = true,
            gamma = gamma,
            primaries = primaries,
            colormatrix = if (dvProf != null) "dolbyvision" else null,
            dolbyVisionProfile = dvProf,
        )
    }

    fun toMediaInfo(source: PlaybackMediaSource?, durationMs: Long): MediaInfo = MediaInfo(
        title = source?.displayName,
        filePath = source?.url,
        containerFormat = source?.displayName?.substringAfterLast('.', "")?.lowercase()?.ifBlank { null },
        videoCodec = videoCodec,
        audioCodec = audioCodecName,
        width = videoW,
        height = videoH,
        fps = videoFps,
        videoBitrate = videoBitrate,
        audioBitrate = audioBitrate,
        audioSampleRate = audioSampleRate,
        audioChannels = audioChannels,
        durationMs = durationMs,
        hdrInfo = buildHdrInfo(),
        hwdecCurrent = if (videoIsHw) "mediacodec-hwc" else "sw",
        requestedHwdec = "mediacodec-hwc",
        vo = "SurfaceView",
        gpuApi = "hwc",
        rotation = rotation,
        pixelWidthHeightRatio = sar,
        engineKind = PlaybackEngineKind.MEDIA3,
        decoderName = videoDecoderName,
        isHardwareDecoded = videoIsHw,
        audioPassthroughActive = audioPassthrough,
    )

    fun emitDecoderDiagIfChanged(hasRenderedFirstFrame: Boolean) {
        if (!PlaybackDiagLog.isEnabled() || !hasRenderedFirstFrame) return
        val hdr = buildHdrInfo()
        val hdrLabel = when {
            hdr?.dolbyVisionProfile != null -> "dv${hdr.dolbyVisionProfile}"
            hdr?.gamma == "pq" -> "hdr10"
            hdr?.gamma == "hlg" -> "hlg"
            else -> "sdr"
        }
        val audioMode = when {
            audioPassthrough -> "passthrough"
            audioDecoderName?.contains("ffmpeg", ignoreCase = true) == true -> "ffmpeg_sw"
            else -> "pcm_hw"
        }
        val key = "$videoDecoderName|$videoIsHw|$audioMode|$audioCodecName|$videoW|$videoH|$hdrLabel"
        if (key == lastDiagDecoderKey) return
        lastDiagDecoderKey = key
        PlaybackDiagLog.decoder(
            DecoderDiagEvent(
                engine = PlaybackEngineKind.MEDIA3,
                videoCodec = videoCodec,
                videoDecoder = videoDecoderName,
                isHw = videoIsHw,
                audioMode = audioMode,
                audioCodec = audioCodecName,
                width = videoW,
                height = videoH,
                fps = videoFps,
                hdr = hdrLabel,
            ),
        )
    }

    fun computeHonestAvSyncMs(player: ExoPlayer, anchor: FrameClockAnchor?): Double? {
        if (!player.isPlaying || player.playbackState != Player.STATE_READY) {
            smoothedAvSyncMs = null
            return null
        }
        if (anchor == null) return null
        val elapsedSinceAnchorNs = SystemClock.elapsedRealtimeNanos() - anchor.recordedMonoNs
        if (elapsedSinceAnchorNs < 0L || elapsedSinceAnchorNs > 2_000_000_000L) return null
        val projectedVideoMs = (anchor.presentationTimeUs / 1000.0) +
            ((elapsedSinceAnchorNs / 1_000_000.0) * anchor.speed.toDouble())
        val rawDeltaMs = projectedVideoMs - player.currentPosition.toDouble()
        if (abs(rawDeltaMs) > 2_000.0) return null
        val prev = smoothedAvSyncMs
        val next = if (prev == null) rawDeltaMs else (prev * 0.7 + rawDeltaMs * 0.3)
        smoothedAvSyncMs = next
        return next
    }
}

@OptIn(UnstableApi::class)
internal interface Media3PlayerListenerHost {
    fun currentExoPlayer(): ExoPlayer?
    fun currentPlayerState(): PlayerState
    fun isFirstFrameRendered(): Boolean
    fun markFirstFrameRendered()
    fun updatePlayerState(transform: (PlayerState) -> PlayerState)
    fun completeLoadTerminal(status: PlaybackStatus)
    fun publishMediaInfoSnapshot()
    fun updateHdrOverlayDimmer()
    fun onVideoSizeUpdated(width: Int, height: Int, unappliedRotationDegrees: Int, pixelWidthHeightRatio: Float)
    fun onFallbackTextCues(lines: List<String>)
    fun onTracksUpdated(tracks: Tracks)
    fun onPlaybackError(error: PlaybackException)
}

@OptIn(UnstableApi::class)
internal class Media3PlayerEventListener(
    private val host: Media3PlayerListenerHost,
) : Player.Listener {

    override fun onPlaybackStateChanged(playbackState: Int) {
        val p = host.currentExoPlayer() ?: return
        val curState = host.currentPlayerState()
        val durationMs = p.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: curState.durationMs
        val playWhenReady = p.playWhenReady

        when (playbackState) {
            Player.STATE_IDLE -> Unit
            Player.STATE_BUFFERING -> {
                val nextStatus = when {
                    curState.status == PlaybackStatus.LOADING || !host.isFirstFrameRendered() -> PlaybackStatus.LOADING
                    playWhenReady -> PlaybackStatus.PLAYING
                    else -> PlaybackStatus.PAUSED
                }
                host.updatePlayerState {
                    it.copy(status = nextStatus, durationMs = durationMs, paused = !playWhenReady, buffering = true, eof = false)
                }
            }
            Player.STATE_READY -> {
                val nextStatus = if (playWhenReady) PlaybackStatus.PLAYING else PlaybackStatus.READY
                host.updatePlayerState {
                    it.copy(
                        status = nextStatus,
                        durationMs = durationMs,
                        paused = !playWhenReady,
                        buffering = false,
                        eof = false,
                        error = null,
                    )
                }
                host.completeLoadTerminal(PlaybackStatus.READY)
                host.publishMediaInfoSnapshot()
            }
            Player.STATE_ENDED -> {
                host.updatePlayerState {
                    it.copy(status = PlaybackStatus.ENDED, durationMs = durationMs, paused = true, buffering = false, eof = true)
                }
                host.completeLoadTerminal(PlaybackStatus.ENDED)
            }
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        val p = host.currentExoPlayer() ?: return
        val stateVal = p.playbackState
        if (stateVal == Player.STATE_READY || stateVal == Player.STATE_BUFFERING) {
            host.updatePlayerState { cur ->
                val nextStatus = when {
                    stateVal == Player.STATE_BUFFERING && !host.isFirstFrameRendered() -> PlaybackStatus.LOADING
                    playWhenReady -> PlaybackStatus.PLAYING
                    else -> PlaybackStatus.PAUSED
                }
                cur.copy(status = nextStatus, paused = !playWhenReady, buffering = stateVal == Player.STATE_BUFFERING)
            }
        }
    }

    override fun onRenderedFirstFrame() = host.markFirstFrameRendered()

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        if (videoSize.width > 0 && videoSize.height > 0) {
            // Media3 VideoSize.width/height 已包含解码器/Surface 应用的旋转，必须同步为未应用旋转角以防二次交换宽高
            @Suppress("DEPRECATION")
            val unapplied = videoSize.unappliedRotationDegrees
            host.onVideoSizeUpdated(videoSize.width, videoSize.height, unapplied, videoSize.pixelWidthHeightRatio)
        }
    }

    override fun onCues(cueGroup: CueGroup) {
        val lines = cueGroup.cues.flatMap { cue ->
            cue.text?.toString()
                ?.split('\n')
                .orEmpty()
                .map(String::trim)
                .filter(String::isNotEmpty)
        }
        host.onFallbackTextCues(lines)
    }

    override fun onTracksChanged(tracks: Tracks) = host.onTracksUpdated(tracks)

    override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
        host.updatePlayerState { it.copy(rate = playbackParameters.speed) }
    }

    override fun onPlayerError(error: PlaybackException) = host.onPlaybackError(error)
}

@OptIn(UnstableApi::class)
internal class Media3TelemetryVideoListener(
    private val telemetry: Media3PlaybackTelemetry,
    private val onHdrChanged: () -> Unit,
    private val onInfoChanged: () -> Unit,
) : VideoRendererEventListener {
    override fun onVideoDecoderInitialized(
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        telemetry.videoDecoderName = decoderName
        telemetry.videoIsHw = !AndroidPlatformInfo.isSoftwareOnlyCodecName(decoderName)
        onInfoChanged()
    }

    override fun onVideoInputFormatChanged(format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
        telemetry.videoCodec = Media3TrackAndStatsMapper.normalizeCodecLabel(format.sampleMimeType, format.codecs)
        telemetry.videoBitrate = format.bitrate.coerceAtLeast(0)
        if (format.frameRate > 0f) telemetry.videoFps = format.frameRate.toDouble()
        if (format.width > 0) telemetry.videoW = format.width
        if (format.height > 0) telemetry.videoH = format.height
        if (format.pixelWidthHeightRatio > 0f) telemetry.sar = format.pixelWidthHeightRatio
        telemetry.rotation = format.rotationDegrees
        telemetry.colorInfo = format.colorInfo
        Media3TrackAndStatsMapper.inferDvProfileFromFormat(format)?.let { telemetry.dvProfile = it }
        onHdrChanged()
        onInfoChanged()
    }

    override fun onDroppedFrames(count: Int, elapsedMs: Long) {
        telemetry.droppedFramesTotal += count
    }

    override fun onVideoDisabled(counters: DecoderCounters) = Unit
}

@OptIn(UnstableApi::class)
internal class Media3TelemetryAudioListener(
    private val telemetry: Media3PlaybackTelemetry,
    private val onInfoChanged: () -> Unit,
) : AudioRendererEventListener {
    override fun onAudioDecoderInitialized(
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        telemetry.audioDecoderName = decoderName
        telemetry.audioPassthrough = false
        onInfoChanged()
    }

    override fun onAudioInputFormatChanged(format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
        telemetry.audioCodecName = Media3TrackAndStatsMapper.normalizeCodecLabel(format.sampleMimeType, format.codecs)
        telemetry.audioBitrate = format.bitrate.coerceAtLeast(0)
        if (format.sampleRate > 0) telemetry.audioSampleRate = format.sampleRate
        if (format.channelCount > 0) telemetry.audioChannels = format.channelCount
        onInfoChanged()
    }

    override fun onAudioTrackInitialized(audioTrackConfig: AudioSink.AudioTrackConfig) {
        telemetry.audioPassthrough = audioTrackConfig.encoding != C.ENCODING_PCM_16BIT &&
            audioTrackConfig.encoding != C.ENCODING_PCM_FLOAT &&
            audioTrackConfig.encoding != C.ENCODING_PCM_24BIT &&
            audioTrackConfig.encoding != C.ENCODING_PCM_32BIT
        onInfoChanged()
    }
}

@OptIn(UnstableApi::class)
internal class Media3TrackSelectionRegistry {
    private data class TrackGroupRef(val groupIndex: Int, val trackIndex: Int, val group: Tracks.Group)

    internal data class TrackRebuildResult(
        val trackList: TrackList,
        val firstExternalAudioId: Int?,
        val firstExternalAudioSelected: Boolean,
    )

    private val videoTrackRefs = LinkedHashMap<Int, TrackGroupRef>()
    private val audioTrackRefs = LinkedHashMap<Int, TrackGroupRef>()
    private val subtitleTrackRefs = LinkedHashMap<Int, TrackGroupRef>()

    fun rebuildTracksSnapshot(
        tracks: Tracks,
        externalAudioLabels: List<String>,
        subtitleEngine: SubtitleEngine,
    ): TrackRebuildResult {
        videoTrackRefs.clear()
        audioTrackRefs.clear()
        subtitleTrackRefs.clear()

        val videos = mutableListOf<TrackInfo>()
        val audios = mutableListOf<TrackInfo>()
        val embeddedSubs = mutableListOf<TrackInfo>()

        var vidId = 1
        var audId = 1
        var subId = 1

        val totalAudioGroups = tracks.groups.count { it.type == C.TRACK_TYPE_AUDIO }
        val extAudioStartGroupOrdinal = (totalAudioGroups - externalAudioLabels.size).coerceAtLeast(0)
        var audioGroupOrdinal = 0
        var firstExternalAudioId: Int? = null
        var firstExternalAudioSelected = false

        tracks.groups.forEachIndexed { gIdx, group ->
            val isExternalAudioGroup = group.type == C.TRACK_TYPE_AUDIO &&
                externalAudioLabels.isNotEmpty() &&
                audioGroupOrdinal >= extAudioStartGroupOrdinal
            val externalAudioLabel = if (isExternalAudioGroup) {
                externalAudioLabels.getOrNull(audioGroupOrdinal - extAudioStartGroupOrdinal)
            } else {
                null
            }
            if (group.type == C.TRACK_TYPE_AUDIO) {
                audioGroupOrdinal += 1
            }
            for (tIdx in 0 until group.length) {
                val fmt = group.getTrackFormat(tIdx)
                val selected = group.isTrackSelected(tIdx)
                val codec = Media3TrackAndStatsMapper.normalizeCodecLabel(fmt.sampleMimeType, fmt.codecs)
                when (group.type) {
                    C.TRACK_TYPE_VIDEO -> {
                        val id = vidId++
                        videoTrackRefs[id] = TrackGroupRef(gIdx, tIdx, group)
                        val label = Media3TrackAndStatsMapper.formatVideoTrackDisplayLabel(
                            label = fmt.label,
                            width = fmt.width,
                            height = fmt.height,
                            bitrate = fmt.bitrate,
                            codec = codec,
                        )
                        videos += TrackInfo(id, TrackType.VIDEO, label, fmt.language, codec, false, selected)
                    }
                    C.TRACK_TYPE_AUDIO -> {
                        val id = audId++
                        audioTrackRefs[id] = TrackGroupRef(gIdx, tIdx, group)
                        val audioTitle = fmt.label?.takeIf { it.isNotBlank() } ?: externalAudioLabel
                        if (isExternalAudioGroup && firstExternalAudioId == null && group.isTrackSupported(tIdx)) {
                            firstExternalAudioId = id
                            firstExternalAudioSelected = selected
                        }
                        audios += TrackInfo(id, TrackType.AUDIO, audioTitle, fmt.language, codec, isExternalAudioGroup, selected)
                    }
                    C.TRACK_TYPE_TEXT -> {
                        val id = subId++
                        subtitleTrackRefs[id] = TrackGroupRef(gIdx, tIdx, group)
                        val extActive = subtitleEngine.activeExternalTrackId != null
                        embeddedSubs += TrackInfo(
                            id = id,
                            type = TrackType.SUBTITLE,
                            title = fmt.label,
                            lang = fmt.language,
                            codec = codec,
                            external = false,
                            selected = selected && !extActive,
                        )
                    }
                }
            }
        }

        val allSubs = embeddedSubs + subtitleEngine.externalTrackInfos()
        return TrackRebuildResult(
            trackList = TrackList(video = videos, audio = audios, subtitle = allSubs),
            firstExternalAudioId = firstExternalAudioId,
            firstExternalAudioSelected = firstExternalAudioSelected,
        )
    }

    fun refreshExternalSubtitleSelection(current: TrackList, subtitleEngine: SubtitleEngine): TrackList {
        val embedded = current.subtitle.filterNot { it.external }
        val extActiveId = subtitleEngine.activeExternalTrackId
        val updatedEmbedded = if (extActiveId != null) embedded.map { it.copy(selected = false) } else embedded
        return current.copy(subtitle = updatedEmbedded + subtitleEngine.externalTrackInfos())
    }

    fun isAudioTrackSupported(id: Int): Boolean =
        audioTrackRefs[id]?.let { it.group.isTrackSupported(it.trackIndex) } == true

    fun selectAudioTrack(selector: DefaultTrackSelector, id: Int) {
        val ref = audioTrackRefs[id] ?: return
        selector.parameters = selector.buildUponParameters()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .addOverride(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.trackIndex))
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .build()
    }

    fun selectVideoTrack(selector: DefaultTrackSelector, id: Int) {
        val ref = videoTrackRefs[id] ?: return
        selector.parameters = selector.buildUponParameters()
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .addOverride(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.trackIndex))
            .build()
    }

    fun selectEmbeddedSubtitleTrack(selector: DefaultTrackSelector, id: Int) {
        val ref = subtitleTrackRefs[id] ?: return
        selector.parameters = selector.buildUponParameters()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .addOverride(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.trackIndex))
            .build()
    }

    fun disableTextTracks(selector: DefaultTrackSelector) {
        selector.parameters = selector.buildUponParameters()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
    }
}

internal data class RuntimeIncompatibleTrack(
    val reason: String,
    val profile: MpvLaunchProfile,
    val diagStage: String,
)

@OptIn(UnstableApi::class)
internal object Media3TrackAndStatsMapper {

    fun detectRuntimeIncompatibleTrack(
        tracks: Tracks,
        hdrCaps: DisplayHdrCapabilities,
    ): RuntimeIncompatibleTrack? {
        var nonDrmRealVideoCount = 0
        var playableRealVideoCount = 0
        var nonDrmAudioCount = 0
        var playableAudioCount = 0

        for (group in tracks.groups) {
            when (group.type) {
                C.TRACK_TYPE_VIDEO -> {
                    for (i in 0 until group.length) {
                        val fmt = group.getTrackFormat(i)
                        val mime = fmt.sampleMimeType.orEmpty().lowercase()
                        val codecs = fmt.codecs.orEmpty().lowercase()

                        // DV Profile 5 on non-DV device -> slim MPV Profile B (libplacebo MMR)
                        if (mime == MimeTypes.VIDEO_DOLBY_VISION || codecs.startsWith("dvhe.") || codecs.startsWith("dvh1.")) {
                            val prof = inferDvProfileFromFormat(fmt)
                            if (prof == 5 && !hdrCaps.canDecodeDv5Hardware) {
                                return RuntimeIncompatibleTrack(
                                    reason = "DV Profile 5 on non-Dolby Vision device; switching to libplacebo tone mapping",
                                    profile = MpvLaunchProfile.DV5_TONEMAP,
                                    diagStage = "tracks_video",
                                )
                            }
                        }
                        // H.264 Hi10P (110=0x6E) / Hi422P (122=0x7A) / Hi444P (244=0xF4)
                        if (mime == MimeTypes.VIDEO_H264 &&
                            (codecs.startsWith("avc1.6e") || codecs.startsWith("avc3.6e") ||
                                codecs.startsWith("avc1.7a") || codecs.startsWith("avc3.7a") ||
                                codecs.startsWith("avc1.f4") || codecs.startsWith("avc3.f4"))
                        ) {
                            return RuntimeIncompatibleTrack(
                                reason = "Detected H.264 10-bit / 4:2:2 / 4:4:4; switching to compatibility software decoder",
                                profile = MpvLaunchProfile.COMPAT_SW,
                                diagStage = "tracks_video",
                            )
                        }

                        val isDrm = fmt.cryptoType != C.CRYPTO_TYPE_NONE ||
                            group.getTrackSupport(i) == C.FORMAT_UNSUPPORTED_DRM
                        val isStillCover = mime.startsWith("image/") ||
                            mime == "video/mjpeg" ||
                            mime == "video/x-motion-jpeg"
                        if (!isDrm && !isStillCover) {
                            nonDrmRealVideoCount += 1
                            if (group.isTrackSelected(i) || group.isTrackSupported(i)) {
                                playableRealVideoCount += 1
                            }
                        }
                    }
                }
                C.TRACK_TYPE_AUDIO -> {
                    for (i in 0 until group.length) {
                        val fmt = group.getTrackFormat(i)
                        val isDrm = fmt.cryptoType != C.CRYPTO_TYPE_NONE ||
                            group.getTrackSupport(i) == C.FORMAT_UNSUPPORTED_DRM
                        if (!isDrm) {
                            nonDrmAudioCount += 1
                            if (group.isTrackSelected(i) || group.isTrackSupported(i)) {
                                playableAudioCount += 1
                            }
                        }
                    }
                }
            }
        }
        if (nonDrmRealVideoCount > 0 && playableRealVideoCount == 0) {
            return RuntimeIncompatibleTrack(
                reason = "No video track supported by Media3; switching to compatibility engine",
                profile = MpvLaunchProfile.COMPAT_SW,
                diagStage = "tracks_video",
            )
        }
        if (nonDrmAudioCount > 0 && playableAudioCount == 0) {
            return RuntimeIncompatibleTrack(
                reason = "No audio track supported by Media3; switching to compatibility engine",
                profile = MpvLaunchProfile.COMPAT_SW,
                diagStage = "tracks_audio",
            )
        }
        return null
    }

    fun formatVideoTrackDisplayLabel(
        label: String?,
        width: Int,
        height: Int,
        bitrate: Int,
        codec: String?,
    ): String? {
        val parts = ArrayList<String>(4)
        val cleanLabel = label?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanLabel != null) parts.add(cleanLabel)
        val resolution = when {
            width > 0 && height > 0 -> "${minOf(width, height)}p"
            height > 0 -> "${height}p"
            else -> null
        }
        if (resolution != null && (cleanLabel == null || !cleanLabel.contains(resolution, ignoreCase = true))) {
            parts.add(resolution)
        }
        if (bitrate > 0) {
            val formattedBitrate = if (bitrate >= 1_000_000) {
                java.lang.String.format(java.util.Locale.US, "%.1f Mbps", bitrate / 1_000_000.0)
            } else {
                "${bitrate / 1_000} kbps"
            }
            parts.add(formattedBitrate)
        }
        val cleanCodec = codec?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (cleanCodec != null && parts.none { it.contains(cleanCodec, ignoreCase = true) }) {
            parts.add(cleanCodec)
        }
        return parts.joinToString(" · ").ifBlank { null }
    }

    fun inferDvProfileFromFormat(format: Format): Int? {
        val codecs = format.codecs.orEmpty().lowercase()
        val match = Regex("""(?:dvhe|dvh1|dvav|dav1)\.0?(\d+)""").find(codecs) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    fun normalizeCodecLabel(mime: String?, codecs: String?): String? {
        val m = mime?.lowercase() ?: return codecs
        return when (m) {
            MimeTypes.VIDEO_H265 -> "hevc"
            MimeTypes.VIDEO_H264 -> "h264"
            MimeTypes.VIDEO_DOLBY_VISION -> "dolbyvision"
            MimeTypes.VIDEO_AV1 -> "av1"
            MimeTypes.VIDEO_VP9 -> "vp9"
            MimeTypes.AUDIO_AC3 -> "ac3"
            MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "eac3"
            MimeTypes.AUDIO_TRUEHD -> "truehd"
            MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD -> "dts"
            MimeTypes.AUDIO_FLAC -> "flac"
            MimeTypes.AUDIO_OPUS -> "opus"
            MimeTypes.AUDIO_VORBIS -> "vorbis"
            MimeTypes.AUDIO_ALAC -> "alac"
            MimeTypes.AUDIO_AAC -> "aac"
            MimeTypes.AUDIO_MPEG -> "mp3"
            MimeTypes.TEXT_SSA, "text/x-ass" -> "ass"
            MimeTypes.APPLICATION_PGS -> "pgs"
            MimeTypes.APPLICATION_VOBSUB -> "vobsub"
            MimeTypes.APPLICATION_SUBRIP -> "srt"
            MimeTypes.TEXT_VTT -> "vtt"
            else -> m.substringAfter('/')
        }
    }

    fun buildUserErrorMessage(context: Context, error: PlaybackException): String = when {
        error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
            isMissingFileCauseChain(error) -> context.localizedStringOrFallback(
            R.string.player_err_media3_file_not_found,
            "File not found or has been moved/deleted",
        )
        error.errorCode == PlaybackException.ERROR_CODE_IO_NO_PERMISSION ||
            hasCauseOfType(error, SecurityException::class.java) -> context.localizedStringOrFallback(
            R.string.player_err_media3_no_permission,
            "Access denied: unable to read this file",
        )
        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> context.localizedStringOrFallback(
            R.string.player_err_media3_network,
            "Network connection timed out or interrupted",
        )
        error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> context.localizedStringOrFallback(
            R.string.player_err_media3_http_status,
            "Media server denied access or file not found",
        )
        error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED -> context.localizedStringOrFallback(
            R.string.player_err_media3_container,
            "Unsupported container format or corrupted file header",
        )
        error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> context.localizedStringOrFallback(
            R.string.player_err_media3_decoder,
            "Hardware decoder initialization failed",
        )
        else -> error.localizedMessage?.takeIf { it.isNotBlank() }
            ?: context.localizedStringOrFallback(
                R.string.player_err_media3_generic,
                "Playback error (${error.errorCodeName})",
                error.errorCodeName,
            )
    }

    private fun isMissingFileCauseChain(error: Throwable?): Boolean {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 10) {
            if (cur is FileNotFoundException) return true
            val msg = cur.message?.lowercase().orEmpty()
            if (msg.contains("filenotfoundexception") ||
                msg.contains("missing file") ||
                msg.contains("no such file") ||
                msg.contains("enoent")
            ) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    private fun <T : Throwable> hasCauseOfType(error: Throwable?, cls: Class<T>): Boolean {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 10) {
            if (cls.isInstance(cur)) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    fun loadSourceErrorMessage(context: Context, errMessage: String? = null): String =
        errMessage?.takeIf { it.isNotBlank() }
            ?: context.localizedStringOrFallback(R.string.player_err_load_source, "Failed to load media source")

    fun extSubSwitchFailedMessage(context: Context): String =
        context.localizedStringOrFallback(R.string.player_msg_ext_sub_switch_failed, "Failed to switch external subtitle")

    fun subLoadFailedMessage(context: Context, displayName: String): String =
        context.localizedStringOrFallback(R.string.player_toast_sub_load_failed, "Failed to load subtitle: $displayName", displayName)

    fun subLoadedMessage(context: Context, displayName: String): String =
        context.localizedStringOrFallback(R.string.player_msg_sub_loaded, "Subtitle loaded: $displayName", displayName)

    fun secSubLoadedMessage(context: Context, displayName: String): String =
        context.localizedStringOrFallback(R.string.player_msg_sec_sub_loaded, "Secondary subtitle loaded: $displayName", displayName)

    fun secSubLoadFailedMessage(context: Context, displayName: String): String =
        context.localizedStringOrFallback(R.string.player_toast_sec_sub_load_failed, "Failed to load secondary subtitle: $displayName", displayName)

    fun audioDelayPassthroughNote(context: Context): String =
        context.localizedStringOrFallback(
            R.string.player_msg_audio_delay_passthrough_note,
            "Audio delay applied (passthrough tracks will apply delay as PCM after switching)",
        )

    fun passthroughFallbackPcmMessage(context: Context): String =
        context.localizedStringOrFallback(
            R.string.player_toast_passthrough_fallback_pcm,
            "HDMI passthrough unavailable; switched to PCM decoding for this playback",
        )

    fun findInvalidResponseCodeException(error: Throwable?): HttpDataSource.InvalidResponseCodeException? {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 10) {
            if (cur is HttpDataSource.InvalidResponseCodeException) return cur
            cur = cur.cause
            depth++
        }
        return null
    }

    fun resolveFrameRateStrategy(mode: TvRefreshRateMode): Int = when (mode) {
        TvRefreshRateMode.OFF -> C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        TvRefreshRateMode.SEAMLESS_ONLY -> C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
        TvRefreshRateMode.ALWAYS -> C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
    }

    fun buildSubtitleStyleConfig(config: PlayerConfig, hdrBrightness: Float): SubtitleStyleConfig = SubtitleStyleConfig(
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

    fun emitHealthHeartbeatIfDue(
        player: ExoPlayer,
        posMs: Long,
        droppedFrames: Int,
        lastHealthAtMs: Long,
    ): Long {
        if (!PlaybackDiagLog.isEnabled() || !player.isPlaying) return lastHealthAtMs
        val now = SystemClock.elapsedRealtime()
        if (now - lastHealthAtMs < 10_000L) return lastHealthAtMs
        PlaybackDiagLog.health(
            engine = PlaybackEngineKind.MEDIA3,
            posMs = posMs,
            dropped = droppedFrames,
            bufMs = (player.bufferedPosition - posMs).coerceAtLeast(0L),
        )
        return now
    }
}
