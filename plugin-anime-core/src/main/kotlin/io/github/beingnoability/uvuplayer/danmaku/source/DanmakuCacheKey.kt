package io.github.beingnoability.uvuplayer.danmaku.source

fun danmakuManualCacheKey(
    isMediaServer: Boolean,
    recordKey: String,
    stableRemoteKey: String?,
    fileHash: String?,
): String? = when {
    isMediaServer -> recordKey
    stableRemoteKey != null -> stableRemoteKey
    else -> fileHash
}
