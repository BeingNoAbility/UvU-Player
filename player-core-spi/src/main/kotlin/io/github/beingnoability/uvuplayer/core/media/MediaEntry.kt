package io.github.beingnoability.uvuplayer.core.media

/** 目录项 (WebDAV / SMB / 本地列表返回的文件或子目录)。 */
public data class MediaEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long = 0,
    val lastModified: Long = 0,
    val mimeType: String? = null,
)
