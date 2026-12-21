package io.github.beingnoability.uvuplayer.smb

import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.MediaKeys
import io.github.beingnoability.uvuplayer.core.media.MediaSource
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/** Android SMB2/3 路径型媒体源。 */
class SmbSource(
    private val connection: SmbConnection,
) : MediaSource {
    override val kind: MediaSourceKind = MediaSourceKind.SMB
    override val displayName: String = connection.name

    private fun client(): AndroidSmbClient = AndroidSmbClient(connection)

    override suspend fun listFolder(path: String): List<MediaEntry> = withContext(Dispatchers.IO) {
        client().use { it.list(path) }
    }

    override suspend fun resolvePlayMedia(entry: MediaEntry): PlayableMedia =
        PlayableMedia(
            url = SmbPlaybackLocator(connection.id, entry.path).toUrl(),
            title = entry.name,
            sourceKind = MediaSourceKind.SMB,
            mediaKey = MediaKeys.smb(connection.id, entry.path),
            fileSizeBytes = entry.size.takeIf { it > 0L },
        )

    override suspend fun testConnection(): Boolean = withContext(Dispatchers.IO) {
        runSuspendCatching { client().use { it.list("") }; true }.getOrDefault(false)
    }

    override suspend fun readTextFile(path: String): String? = withContext(Dispatchers.IO) {
        runSuspendCatching {
            client().use { smb ->
                smb.openRead(path).use { source ->
                    if (source.size !in 0L..MAX_TEXT_FILE_BYTES) return@runSuspendCatching null
                    val output = ByteArrayOutputStream(source.size.toInt())
                    val buffer = ByteArray(IO_BUFFER_BYTES)
                    var offset = 0L
                    while (offset < source.size) {
                        currentCoroutineContext().ensureActive()
                        val count = source.read(
                            offset,
                            buffer,
                            (source.size - offset).coerceAtMost(buffer.size.toLong()).toInt(),
                        )
                        if (count <= 0) return@runSuspendCatching null
                        output.write(buffer, 0, count)
                        offset += count
                    }
                    output.toString(Charsets.UTF_8.name())
                }
            }
        }.getOrNull()
    }

    override suspend fun downloadToFile(path: String, dest: File, maxBytes: Long): Boolean =
        withContext(Dispatchers.IO) {
            var succeeded = false
            try {
                succeeded = runSuspendCatching {
                    if (maxBytes < 0L) return@runSuspendCatching false
                    dest.parentFile?.mkdirs()
                    client().use { smb ->
                        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                            if (cause is CancellationException) smb.abort()
                        }
                        try {
                            smb.openRead(path).use { source ->
                                if (source.size > maxBytes) return@runSuspendCatching false
                                dest.outputStream().use { output ->
                                    var offset = 0L
                                    val buffer = ByteArray(DEFAULT_COPY_BUFFER_SIZE)
                                    while (offset < source.size) {
                                        currentCoroutineContext().ensureActive()
                                        val count = source.read(
                                            offset,
                                            buffer,
                                            (source.size - offset).coerceAtMost(buffer.size.toLong()).toInt(),
                                        )
                                        if (count <= 0) break
                                        if (offset > maxBytes - count.toLong()) return@runSuspendCatching false
                                        output.write(buffer, 0, count)
                                        offset += count
                                    }
                                    offset == source.size
                                }
                            }
                        } finally {
                            cancelHandle?.dispose()
                        }
                    }
                }.getOrDefault(false)
                succeeded
            } finally {
                if (!succeeded) runCatching { dest.delete() }
            }
        }

    override fun close() = Unit

    private companion object {
        const val MAX_TEXT_FILE_BYTES = 8L * 1024L * 1024L
        const val IO_BUFFER_BYTES = 64 * 1024
        const val DEFAULT_COPY_BUFFER_SIZE = 64 * 1024
    }
}
