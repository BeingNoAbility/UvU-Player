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

    /**
     * 按候选文件名顺序探测并有界读取目录封面原字节（严禁超过 [maxBytes]，不存在返回 null）。
     * 各源复用自身认证、TLS 与跨源剥头管线，绝不对外泄漏凭据头。
     */
    suspend fun loadFolderCover(
        folderPath: String,
        candidateNames: List<String>,
        maxBytes: Int,
    ): ByteArray? = null
}
