package io.github.beingnoability.uvuplayer.ui.player

import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngine
import io.github.beingnoability.uvuplayer.core.player.isTerminalPlaybackState
import io.github.beingnoability.uvuplayer.core.player.shouldPersistPeriodicPlayback
import io.github.beingnoability.uvuplayer.platform.AppLogger
import io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.playback.nextPlaybackWriteTimestamp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

internal data class ActiveEpisodeSnapshot(
    val recordKey: String,
    val providerId: String,
    val mediaIdentityUrl: String,
    val contentUri: String?,
    val recordTitle: String,
    @Volatile var lastValidPositionMs: Long = 0L,
    @Volatile var lastValidDurationMs: Long = 0L,
) {
    companion object {
        fun from(prepared: PreparedEpisodeInfo): ActiveEpisodeSnapshot = ActiveEpisodeSnapshot(
            recordKey = prepared.recordKey,
            providerId = prepared.providerId,
            mediaIdentityUrl = prepared.recordUrl.ifBlank { prepared.playUrl },
            contentUri = prepared.contentUri,
            recordTitle = prepared.recordTitle,
        )
    }
}

internal suspend fun persistEpisodePlaybackProgress(
    episode: ActiveEpisodeSnapshot,
    positionMs: Long,
    durationMs: Long,
    eof: Boolean,
    recordRepo: PlaybackRecordRepository,
): Boolean {
    val effectiveDur = durationMs.takeIf { it > 0L } ?: episode.lastValidDurationMs
    val effectivePos = if (eof) {
        effectiveDur.takeIf { it > 0L }
            ?: positionMs.takeIf { it > 0L }
            ?: episode.lastValidPositionMs
    } else {
        positionMs.takeIf { it > 0L } ?: episode.lastValidPositionMs
    }
    if (!eof && !shouldPersistFinalPlayback(effectivePos)) return false
    val completed = if (eof || (effectiveDur > 0L && effectivePos.toDouble() / effectiveDur >= 0.90)) 1L else 0L
    val progress = if (effectiveDur > 0L) (effectivePos.toDouble() / effectiveDur).coerceIn(0.0, 1.0) else 0.0
    val existing = runSuspendCatching { recordRepo.getByMediaKey(episode.recordKey) }.getOrNull()
    if (existing == null) {
        recordRepo.upsert(
            PlaybackRecord(
                id = 0L,
                media_key = episode.recordKey,
                source_kind = episode.providerId,
                url = episode.mediaIdentityUrl,
                content_uri = episode.contentUri,
                title = episode.recordTitle,
                position_ms = effectivePos.coerceAtLeast(0L),
                duration_ms = effectiveDur.coerceAtLeast(0L),
                watch_progress = progress,
                is_completed = completed,
                last_played_at = nextPlaybackWriteTimestamp(),
            ),
        )
    } else {
        recordRepo.finishPlayback(
            mediaKey = episode.recordKey,
            positionMs = effectivePos.coerceAtLeast(0L),
            durationMs = effectiveDur.coerceAtLeast(0L),
            watchProgress = progress,
            isCompleted = completed,
            lastPlayedAt = nextPlaybackWriteTimestamp(existing.last_played_at),
        )
    }
    return true
}

/**
 * 播放进度读取、周期持久化、切集/退后台落盘与退出终态写入协作类。
 * 全部写入经由 [PlaybackProgressWriter] 单消费者协程严格 FIFO 串行落盘，
 * 读取前通过 [PlaybackProgressWriter.flush] 保证快退快进 Read-Your-Own-Writes。
 */
internal class PlaybackProgressCoordinator(
    private val recordRepo: PlaybackRecordRepository,
    private val progressWriter: PlaybackProgressWriter = PlaybackProgressWriter.default,
) {
    private val closed = AtomicBoolean(false)

    @Volatile
    var recordHistoryEnabled: Boolean = true

    @Volatile
    var activeEpisode: ActiveEpisodeSnapshot? = null
        private set

    fun activateEpisode(snapshot: ActiveEpisodeSnapshot?) {
        activeEpisode = snapshot
    }

    fun onPositionUpdate(positionMs: Long) {
        if (positionMs > 0L) {
            activeEpisode?.lastValidPositionMs = positionMs
        }
    }

    fun onDurationUpdate(durationMs: Long) {
        if (durationMs > 0L) {
            activeEpisode?.lastValidDurationMs = durationMs
        }
    }

    suspend fun readResumePositionMs(
        prepared: PreparedEpisodeInfo,
        explicitResumeMs: Long? = null,
    ): Long? {
        if (explicitResumeMs != null) {
            return explicitResumeMs.takeIf { it > 0L }
        }
        if (!recordHistoryEnabled) {
            return null
        }
        val record = runSuspendCatching {
            progressWriter.flush()
            recordRepo.getByMediaKey(prepared.recordKey)
        }.getOrNull()
        val ownResume = record?.takeIf { it.is_completed == 0L && it.position_ms > 5_000L }?.position_ms
        return ownResume ?: prepared.initialPositionMs.takeIf { it > 5_000L }
    }

    fun enqueueEpisodeSwitch(
        previousEpisode: ActiveEpisodeSnapshot,
        positionMs: Long,
        durationMs: Long,
        eof: Boolean,
        logger: AppLogger?,
    ) {
        if (closed.get() || !recordHistoryEnabled) return
        progressWriter.enqueueWrite("save previous episode progress on switch", logger) {
            persistEpisodePlaybackProgress(
                episode = previousEpisode,
                positionMs = positionMs,
                durationMs = durationMs,
                eof = eof,
                recordRepo = recordRepo,
            )
        }
    }

    fun persistOnLifecycleStop(
        positionMs: Long,
        durationMs: Long,
        eof: Boolean,
        logger: AppLogger?,
    ) {
        if (closed.get() || !recordHistoryEnabled) return
        val episode = activeEpisode ?: return
        if (positionMs <= 0L && episode.lastValidPositionMs <= 0L && !eof) return
        progressWriter.enqueueWrite("persist progress on ON_STOP", logger) {
            persistEpisodePlaybackProgress(
                episode = episode,
                positionMs = positionMs,
                durationMs = durationMs,
                eof = eof,
                recordRepo = recordRepo,
            )
        }
    }

    fun launchPeriodicPersistence(
        scope: CoroutineScope,
        episode: ActiveEpisodeSnapshot,
        isRequestActive: () -> Boolean,
        engine: PlaybackEngine,
        logger: AppLogger?,
    ): Job = scope.launch {
        if (!recordHistoryEnabled || closed.get()) return@launch
        val existingResult = runSuspendCatching {
            progressWriter.flush()
            recordRepo.getByMediaKey(episode.recordKey)
        }
        if (existingResult.isFailure || !isRequestActive() || closed.get() || !recordHistoryEnabled) return@launch
        val existing = existingResult.getOrNull()
        val initPos = existing?.takeIf { it.is_completed == 0L }?.position_ms ?: engine.position.value
        val initDuration = engine.state.value.durationMs
        val initProgress = if (initDuration > 0L) (initPos.toDouble() / initDuration).coerceIn(0.0, 1.0) else 0.0
        val initTimestamp = nextPlaybackWriteTimestamp()
        progressWriter.enqueueWrite("initialize playback record", logger) {
            if (!closed.get() && isRequestActive()) {
                recordRepo.upsert(
                    PlaybackRecord(
                        id = 0L,
                        media_key = episode.recordKey,
                        source_kind = episode.providerId,
                        url = episode.mediaIdentityUrl,
                        content_uri = episode.contentUri,
                        title = episode.recordTitle,
                        position_ms = initPos.coerceAtLeast(0L),
                        duration_ms = initDuration.coerceAtLeast(0L),
                        watch_progress = initProgress,
                        is_completed = existing?.is_completed ?: 0L,
                        last_played_at = initTimestamp,
                    ),
                )
            }
        }
        var lastPersistedPositionMs = initPos
        while (isRequestActive() && !closed.get() && recordHistoryEnabled) {
            delay(10_000)
            if (!isRequestActive() || closed.get() || !recordHistoryEnabled) return@launch
            val currentState = engine.state.value
            if (currentState.isTerminalPlaybackState()) return@launch
            val pos = engine.position.value
            val dur = currentState.durationMs
            if (currentState.shouldPersistPeriodicPlayback(pos, lastPersistedPositionMs)) {
                val recordedAt = nextPlaybackWriteTimestamp()
                val progress = (pos.toDouble() / dur).coerceIn(0.0, 1.0)
                val accepted = progressWriter.enqueueWrite("periodic playback progress", logger) {
                    if (!closed.get() && isRequestActive()) {
                        recordRepo.updatePosition(episode.recordKey, pos, progress, recordedAt)
                    }
                }
                if (accepted) {
                    lastPersistedPositionMs = pos
                }
            }
        }
    }

    /** 非阻塞提交退出最终进度落盘（零 runBlocking、零主线程等待）。 */
    fun submitFinalOnCleared(
        finalEpisode: ActiveEpisodeSnapshot?,
        finalPos: Long,
        finalDuration: Long,
        finalEof: Boolean,
        logger: AppLogger?,
    ) {
        if (!closed.compareAndSet(false, true)) return
        if (!recordHistoryEnabled) return
        val episode = finalEpisode ?: return
        progressWriter.enqueueWrite("persist playback record on exit", logger) {
            persistEpisodePlaybackProgress(
                episode = episode,
                positionMs = finalPos,
                durationMs = finalDuration,
                eof = finalEof,
                recordRepo = recordRepo,
            )
        }
    }
}
