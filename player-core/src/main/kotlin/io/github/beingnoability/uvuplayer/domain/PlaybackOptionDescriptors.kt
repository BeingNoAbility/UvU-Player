package io.github.beingnoability.uvuplayer.domain

import androidx.annotation.StringRes
import io.github.beingnoability.uvuplayer.core.R

/**
 * 播放与解码选项单一真相描述（供系统设置页与播放器内快捷设置抽屉共用，消除文案漂移）。
 */
data class PlaybackOptionDescriptor<T>(
    val value: T,
    @param:StringRes val labelRes: Int,
)

object PlaybackOptionDescriptors {
    val hwdecOptions: List<PlaybackOptionDescriptor<String>> = listOf(
        PlaybackOptionDescriptor("auto-copy", R.string.enum_hwdec_auto_copy),
        PlaybackOptionDescriptor("mediacodec-copy", R.string.enum_hwdec_mediacodec_copy),
        PlaybackOptionDescriptor("mediacodec", R.string.enum_hwdec_mediacodec),
        PlaybackOptionDescriptor("no", R.string.enum_hwdec_no),
    )

    val audioOutputOptions: List<PlaybackOptionDescriptor<String>> = listOf(
        PlaybackOptionDescriptor("audiotrack", R.string.enum_audio_out_audiotrack),
        PlaybackOptionDescriptor("aaudio", R.string.enum_audio_out_aaudio),
        PlaybackOptionDescriptor("opensles", R.string.enum_audio_out_opensles),
    )

    val subtitleStyleOverrideOptions: List<PlaybackOptionDescriptor<String>> = listOf(
        PlaybackOptionDescriptor("no", R.string.enum_sub_style_no),
        PlaybackOptionDescriptor("scale", R.string.enum_sub_style_scale),
        PlaybackOptionDescriptor("force", R.string.enum_sub_style_force),
    )
}
