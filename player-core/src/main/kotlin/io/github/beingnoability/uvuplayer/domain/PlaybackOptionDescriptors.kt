package io.github.beingnoability.uvuplayer.domain

/**
 * 播放与解码选项单一真相描述（供系统设置页与播放器内快捷设置抽屉共用，消除文案漂移）。
 */
data class PlaybackOptionDescriptor<T>(
    val value: T,
    val label: String,
)

object PlaybackOptionDescriptors {
    val hwdecOptions: List<PlaybackOptionDescriptor<String>> = listOf(
        PlaybackOptionDescriptor("auto-copy", "自动安全硬解 (auto-copy)"),
        PlaybackOptionDescriptor("mediacodec-copy", "MediaCodec 拷回"),
        PlaybackOptionDescriptor("mediacodec", "MediaCodec 零拷贝直出"),
        PlaybackOptionDescriptor("no", "软件解码"),
    )

    val audioOutputOptions: List<PlaybackOptionDescriptor<String>> = listOf(
        PlaybackOptionDescriptor("audiotrack", "AudioTrack (兼容性最佳)"),
        PlaybackOptionDescriptor("aaudio", "AAudio (低延迟)"),
        PlaybackOptionDescriptor("opensles", "OpenSL ES"),
    )

    val subtitleStyleOverrideOptions: List<PlaybackOptionDescriptor<String>> = listOf(
        PlaybackOptionDescriptor("no", "保留特效 (推荐)"),
        PlaybackOptionDescriptor("scale", "仅缩放字号"),
        PlaybackOptionDescriptor("force", "强制统一风格"),
    )
}
