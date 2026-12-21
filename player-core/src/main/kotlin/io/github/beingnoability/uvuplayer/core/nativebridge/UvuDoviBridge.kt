package io.github.beingnoability.uvuplayer.core.nativebridge

/**
 * MIT `libdovi.so`（`quietvoid/dovi_tool` C-API）JNI 桥：
 * 用于将 Blu-ray Remux Dolby Vision Profile 7（MEL/FEL）的 HEVC UNSPEC62 RPU 实时重写为 Profile 8.1，
 * 使支持 DV 8.1 的电视与旗舰手机通过 Media3 零拷贝硬解直出杜比视界。
 */
internal object UvuDoviBridge {

    fun isAvailable(): Boolean {
        if (!UvuNativeLoader.ensureLibDoviLoaded()) return false
        return runCatching { nativeIsAvailable() }.getOrDefault(false)
    }

    /**
     * 将不含起始码/长度前缀的 HEVC NAL type 62（`0x7C 0x01 ...`）实时转换为 Profile 8.1 RPU NAL。
     * 转换失败返回 `null`。
     */
    fun convertDv7RpuTo81(nalu: ByteArray, offset: Int = 0, length: Int = nalu.size - offset): ByteArray? {
        if (!isAvailable() || offset < 0 || length <= 2 || offset + length > nalu.size) return null
        return nativeConvertDv7RpuTo81(nalu, offset, length)
    }

    @JvmStatic private external fun nativeIsAvailable(): Boolean
    @JvmStatic private external fun nativeConvertDv7RpuTo81(
        nalu: ByteArray,
        offset: Int,
        length: Int,
    ): ByteArray?
}
