package io.github.beingnoability.uvuplayer.core.nativebridge

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * 复用 Maven Central `dev.jdtech.mpv:libmpv:1.1.0` 内已有 FFmpeg 9.0.2 (`libavcodec`/`libswresample`/`libavutil`) 的音频解码 JNI 桥。
 * 所有 native 方法名受 `player-core/consumer-rules.pro` 保护。
 */
internal object UvuFfmpegAudioBridge {
    const val AUDIO_ERR_RECOVERABLE = -1
    const val AUDIO_ERR_FATAL = -2

    private val codecSupportCache = ConcurrentHashMap<String, Boolean>()

    fun isAvailable(): Boolean {
        if (!UvuNativeLoader.ensureFfmpegAudioLoaded()) return false
        return runCatching { nativeIsAvailable() }.getOrDefault(false)
    }

    fun supportsCodec(codecName: String): Boolean {
        if (codecName.isBlank()) return false
        codecSupportCache[codecName]?.let { return it }
        if (!isAvailable()) return false
        val supported = runCatching { nativeSupportsCodec(codecName) }.getOrDefault(false)
        codecSupportCache[codecName] = supported
        return supported
    }

    fun createDecoder(
        codecName: String,
        extraData: ByteArray?,
        outputFloat: Boolean,
        rawSampleRate: Int,
        rawChannelCount: Int,
    ): Long {
        if (!isAvailable()) return 0L
        return nativeCreateDecoder(codecName, extraData, outputFloat, rawSampleRate, rawChannelCount)
    }

    fun flushDecoder(handle: Long) {
        if (handle != 0L) nativeFlushDecoder(handle)
    }

    fun decodePacket(
        handle: Long,
        inputBuffer: ByteBuffer,
        inputOffset: Int,
        inputSize: Int,
        outMeta: IntArray,
    ): Int = nativeDecodePacket(handle, inputBuffer, inputOffset, inputSize, outMeta)

    fun copyDecodedPcm(
        handle: Long,
        dstBuffer: ByteBuffer,
        byteCount: Int,
    ): Boolean = nativeCopyDecodedPcm(handle, dstBuffer, byteCount)

    fun releaseDecoder(handle: Long) {
        if (handle != 0L) nativeReleaseDecoder(handle)
    }

    fun downmixToStereo(
        inBuffer: ByteBuffer,
        inOffset: Int,
        outBuffer: ByteBuffer,
        outOffset: Int,
        frameCount: Int,
        inChannels: Int,
        isFloat: Boolean,
        mode: Int,
    ): Boolean {
        if (!inBuffer.isDirect || !outBuffer.isDirect) return false
        if (!UvuNativeLoader.ensureBridgeLoaded()) return false
        return runCatching {
            nativeDownmixToStereo(inBuffer, inOffset, outBuffer, outOffset, frameCount, inChannels, isFloat, mode)
        }.getOrDefault(false)
    }

    @JvmStatic private external fun nativeIsAvailable(): Boolean
    @JvmStatic private external fun nativeSupportsCodec(codecName: String): Boolean
    @JvmStatic private external fun nativeCreateDecoder(
        codecName: String,
        extraData: ByteArray?,
        outputFloat: Boolean,
        rawSampleRate: Int,
        rawChannelCount: Int,
    ): Long
    @JvmStatic private external fun nativeFlushDecoder(handle: Long)
    @JvmStatic private external fun nativeDecodePacket(
        handle: Long,
        inputByteBuffer: ByteBuffer,
        inputOffset: Int,
        inputSize: Int,
        outMeta: IntArray,
    ): Int
    @JvmStatic private external fun nativeCopyDecodedPcm(
        handle: Long,
        dstByteBuffer: ByteBuffer,
        byteCount: Int,
    ): Boolean
    @JvmStatic private external fun nativeReleaseDecoder(handle: Long)
    @JvmStatic private external fun nativeDownmixToStereo(
        inBuf: ByteBuffer,
        inOff: Int,
        outBuf: ByteBuffer,
        outOff: Int,
        frameCount: Int,
        inChannels: Int,
        isFloat: Boolean,
        mode: Int,
    ): Boolean
}
