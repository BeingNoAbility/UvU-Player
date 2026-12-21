package io.github.beingnoability.uvuplayer.core.media

import java.io.File

/** 媒体来源抽象：统一 WebDAV / SMB / 本地。 */
interface MediaSource : AutoCloseable {
    val kind: MediaSourceKind
    val displayName: String

    suspend fun listFolder(path: String): List<MediaEntry>

    suspend fun resolvePlayMedia(entry: MediaEntry): PlayableMedia

    suspend fun testConnection(): Boolean

    suspend fun listFolderAll(path: String): List<MediaEntry> = listFolder(path)

    suspend fun readTextFile(path: String): String? = null

    suspend fun downloadToFile(
        path: String,
        dest: File,
        maxBytes: Long = Long.MAX_VALUE,
    ): Boolean = false

    suspend fun deleteFile(path: String): Boolean = false
}
