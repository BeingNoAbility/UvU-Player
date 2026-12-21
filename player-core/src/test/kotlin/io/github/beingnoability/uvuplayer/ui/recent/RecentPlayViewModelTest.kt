package io.github.beingnoability.uvuplayer.ui.recent

import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RecentPlayViewModelTest {

    private class FakePlaybackRepo(initial: List<PlaybackRecord>) : PlaybackRecordRepository {
        private val items = initial.associateBy { it.media_key }.toMutableMap()
        private val _version = MutableStateFlow(0L)
        override val changeVersion: StateFlow<Long> = _version
        val deletedKeys = mutableListOf<String>()
        var clearCount = 0

        override suspend fun getByMediaKey(mediaKey: String): PlaybackRecord? = items[mediaKey]
        override suspend fun getByMediaKeys(mediaKeys: List<String>): Map<String, PlaybackRecord> =
            mediaKeys.mapNotNull { key -> items[key]?.let { key to it } }.toMap()
        override suspend fun upsert(record: PlaybackRecord) {
            items[record.media_key] = record
            _version.value++
        }
        override suspend fun finishPlayback(
            mediaKey: String,
            positionMs: Long,
            durationMs: Long,
            watchProgress: Double,
            isCompleted: Long,
            lastPlayedAt: Long,
        ) = Unit
        override suspend fun updatePosition(
            mediaKey: String,
            positionMs: Long,
            watchProgress: Double,
            lastPlayedAt: Long,
        ) = Unit
        override suspend fun listAll(): List<PlaybackRecord> =
            items.values.sortedByDescending { it.last_played_at }
        override suspend fun listPage(limit: Long, offset: Long): List<PlaybackRecord> =
            items.values.sortedByDescending { it.last_played_at }
        override suspend fun deleteByKey(mediaKey: String) {
            deletedKeys += mediaKey
            items.remove(mediaKey)
            _version.value++
        }
        override suspend fun deleteByPrefix(prefix: String) {
            items.keys.filter { it.startsWith(prefix) }.forEach { items.remove(it) }
            _version.value++
        }
        override suspend fun deleteAll() {
            clearCount++
            items.clear()
            _version.value++
        }
        override suspend fun count(): Long = items.size.toLong()
    }

    private fun sampleRecord(key: String, progress: Double, completed: Long = 0L, playedAt: Long = 1000L) = PlaybackRecord(
        id = 1L,
        media_key = key,
        url = "https://example.com/$key.mp4",
        content_uri = null,
        title = "$key.mp4",
        source_kind = "WEBDAV",
        position_ms = (progress * 1_000_000L).toLong(),
        duration_ms = 1_000_000L,
        watch_progress = progress,
        is_completed = completed,
        last_played_at = playedAt,
    )

    @Test
    fun `undo cancels delete without DB write and second delete flushes first in order`() = runBlocking {
        val r1 = sampleRecord("k1", 0.4, playedAt = 3000L)
        val r2 = sampleRecord("k2", 0.5, playedAt = 2000L)
        val repo = FakePlaybackRepo(listOf(r1, r2))
        val notified = mutableListOf<String>()
        val deletedThumbs = mutableListOf<String>()
        val workScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val commitScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = RecentPlayViewModel(
                playbackRepo = repo,
                ioDispatcher = Dispatchers.Unconfined,
                scopeOverride = workScope,
                commitScope = commitScope,
                undoWindowMs = 60_000L,
                runWriteBarrier = { it() },
                flushProgressWriter = {},
                onNotifyHistoryRemoved = { notified += it },
                onNotifyHistoryCleared = {},
                onDeleteThumbnail = { deletedThumbs += it },
                onDeleteAllThumbnails = {},
            )
            vm.refresh()
            assertEquals(listOf("k1", "k2"), vm.uiState.value.visibleRecords.map { it.media_key })

            // Delete k1 then undo -> zero DB/plugin/thumbnail side effects
            vm.scheduleUndoableDelete("k1")
            assertEquals(listOf("k2"), vm.uiState.value.visibleRecords.map { it.media_key })
            assertTrue(vm.undoDelete("k1"))
            assertEquals(listOf("k1", "k2"), vm.uiState.value.visibleRecords.map { it.media_key })
            assertTrue(repo.deletedKeys.isEmpty())
            assertTrue(notified.isEmpty())
            assertTrue(deletedThumbs.isEmpty())

            // Delete k1 then immediately delete k2 -> k1 commits immediately, k2 stays pending
            vm.scheduleUndoableDelete("k1")
            vm.scheduleUndoableDelete("k2")
            assertEquals(listOf("k1"), repo.deletedKeys)
            assertEquals(listOf("k1"), notified)
            assertEquals(listOf("k1"), deletedThumbs)
            assertTrue(vm.uiState.value.visibleRecords.isEmpty())

            // Cancel workScope (simulating tab dispose / ViewModel clear) then flush commits k2 on independent commitScope
            workScope.cancel()
            vm.flushPendingDeletes()?.join()
            assertEquals(listOf("k1", "k2"), repo.deletedKeys)
            assertEquals(listOf("k1", "k2"), notified)
        } finally {
            workScope.cancel()
            commitScope.cancel()
        }
    }

    @Test
    fun `dismissing superseded first snackbar via commitPendingDelete does not flush second undoable record`() = runBlocking {
        val r1 = sampleRecord("k1", 0.4, playedAt = 3000L)
        val r2 = sampleRecord("k2", 0.5, playedAt = 2000L)
        val repo = FakePlaybackRepo(listOf(r1, r2))
        val notified = mutableListOf<String>()
        val workScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val commitScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = RecentPlayViewModel(
                playbackRepo = repo,
                ioDispatcher = Dispatchers.Unconfined,
                scopeOverride = workScope,
                commitScope = commitScope,
                undoWindowMs = 60_000L,
                runWriteBarrier = { it() },
                flushProgressWriter = {},
                onNotifyHistoryRemoved = { notified += it },
                onNotifyHistoryCleared = {},
            )
            vm.refresh()
            vm.scheduleUndoableDelete("k1")
            // Immediately delete k2 -> k1 commits immediately, k2 stays undoable
            vm.scheduleUndoableDelete("k2")
            // Simulate Snackbar A resuming with SnackbarResult.Dismissed and calling commitPendingDelete("k1")
            val noopJob = vm.commitPendingDelete("k1")
            assertEquals(null, noopJob)
            assertEquals(listOf("k1"), repo.deletedKeys)
            assertEquals(listOf("k1"), notified)

            // User taps Undo on Snackbar B -> k2 MUST still be restored and never deleted from DB
            assertTrue(vm.undoDelete("k2"))
            assertEquals(listOf("k2"), vm.uiState.value.visibleRecords.map { it.media_key })
            assertEquals(listOf("k1"), repo.deletedKeys)
        } finally {
            workScope.cancel()
            commitScope.cancel()
        }
    }

    @Test
    fun `resetProgressForRestart zeroes position and selectHeroContinueRecord prefers unfinished record`() = runBlocking {
        val completed = sampleRecord("done", 0.98, completed = 1L, playedAt = 5000L)
        val inProgress = sampleRecord("wip", 0.35, completed = 0L, playedAt = 4000L)
        assertEquals("wip", selectHeroContinueRecord(listOf(completed, inProgress))?.media_key)
        assertEquals("done", selectHeroContinueRecord(listOf(completed))?.media_key)

        val repo = FakePlaybackRepo(listOf(inProgress))
        val workScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val commitScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val vm = RecentPlayViewModel(
                playbackRepo = repo,
                ioDispatcher = Dispatchers.Unconfined,
                scopeOverride = workScope,
                commitScope = commitScope,
                runWriteBarrier = { it() },
                flushProgressWriter = {},
                onNotifyHistoryRemoved = {},
                onNotifyHistoryCleared = {},
            )
            vm.refresh()
            vm.resetProgressForRestart(inProgress)
            val saved = repo.getByMediaKey("wip")!!
            assertEquals(0L, saved.position_ms)
            assertEquals(0.0, saved.watch_progress)
            assertEquals(0L, saved.is_completed)
        } finally {
            workScope.cancel()
            commitScope.cancel()
        }
    }
}
