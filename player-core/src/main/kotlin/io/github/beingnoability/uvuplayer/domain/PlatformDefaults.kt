package io.github.beingnoability.uvuplayer.domain

/** Android actual: 默认 MediaCodec 直出(零拷贝最省电; 个别片源可能花屏, 可在设置切回拷回)。 */
fun defaultHwdec(): String = "mediacodec"

fun defaultAudioOutput(): String = "audiotrack"
