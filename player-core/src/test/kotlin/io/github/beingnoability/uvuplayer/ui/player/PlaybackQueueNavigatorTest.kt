package io.github.beingnoability.uvuplayer.ui.player

import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackQueueNavigatorTest {

    private fun sampleQueue(
        count: Int,
        currentIndex: Int = 0,
        prefix: String = "ep",
    ): PlaybackQueue {
        val items = List(count) { idx ->
            PlayableMedia(
                url = "https://example.test/$prefix/$idx.mkv",
                title = "$prefix-${idx + 1}",
                sourceKind = MediaSourceKind.WEBDAV,
                mediaKey = "webdav:c1:/$prefix/$idx.mkv",
            )
        }
        return PlaybackQueue(items = items, currentIndex = currentIndex)
    }

    @Test
    fun `PlaybackEndBehavior exposes autoAdvancesQueue and cycles cleanly through all 5 modes`() {
        assertTrue(PlaybackEndBehavior.AUTO_NEXT.autoAdvancesQueue)
        assertTrue(PlaybackEndBehavior.LOOP_LIST.autoAdvancesQueue)
        assertTrue(PlaybackEndBehavior.SHUFFLE.autoAdvancesQueue)
        assertFalse(PlaybackEndBehavior.REPEAT_ONE.autoAdvancesQueue)
        assertFalse(PlaybackEndBehavior.PAUSE.autoAdvancesQueue)

        var mode = PlaybackEndBehavior.AUTO_NEXT
        val visited = mutableListOf(mode)
        repeat(PlaybackEndBehavior.entries.size) {
            mode = mode.nextMode()
            visited += mode
        }
        assertEquals(
            listOf(
                PlaybackEndBehavior.AUTO_NEXT,
                PlaybackEndBehavior.LOOP_LIST,
                PlaybackEndBehavior.REPEAT_ONE,
                PlaybackEndBehavior.SHUFFLE,
                PlaybackEndBehavior.PAUSE,
                PlaybackEndBehavior.AUTO_NEXT,
            ),
            visited,
        )
    }

    @Test
    fun `single-item and null queues never auto-advance or step in any playback mode`() {
        val nav = PlaybackQueueNavigator(Random(42))
        val single = sampleQueue(count = 1, currentIndex = 0)
        for (mode in PlaybackEndBehavior.entries) {
            assertNull(nav.peekNextAutoIndex(null, mode))
            assertNull(nav.peekNextAutoIndex(single, mode))
            assertEquals(QueueStepPreview.SingleOrEmpty, nav.previewStep(null, mode, 1))
            assertEquals(QueueStepPreview.SingleOrEmpty, nav.previewStep(single, mode, 1))
            assertEquals(QueueStepPreview.SingleOrEmpty, nav.previewStep(single, mode, -1))
            assertFalse(nav.hasPrevious(null, mode))
            assertFalse(nav.hasNext(null, mode))
            assertFalse(nav.hasPrevious(single, mode))
            assertFalse(nav.hasNext(single, mode))
        }
    }

    @Test
    fun `AUTO_NEXT REPEAT_ONE and PAUSE step linearly and enforce bounds`() {
        val nav = PlaybackQueueNavigator(Random(42))
        val first = sampleQueue(count = 3, currentIndex = 0)
        val middle = first.copy(currentIndex = 1)
        val last = first.copy(currentIndex = 2)

        for (mode in listOf(PlaybackEndBehavior.AUTO_NEXT, PlaybackEndBehavior.REPEAT_ONE, PlaybackEndBehavior.PAUSE)) {
            nav.syncQueue(first, mode)
            assertFalse(nav.hasPrevious(first, mode))
            assertTrue(nav.hasNext(first, mode))
            assertEquals(QueueStepPreview.AtFirst, nav.previewStep(first, mode, -1))

            assertEquals(QueueStepPreview.Target(1), nav.previewStep(first, mode, 1))
            assertEquals(QueueStepPreview.Target(2), nav.previewStep(first.copy(currentIndex = 1), mode, 1))
            assertEquals(QueueStepPreview.AtLast, nav.previewStep(last, mode, 1))
            assertEquals(2, nav.commitPreview(last, mode))

            nav.syncQueue(middle, mode)
            assertTrue(nav.hasPrevious(middle, mode))
            assertTrue(nav.hasNext(middle, mode))

            nav.syncQueue(last, mode)
            assertTrue(nav.hasPrevious(last, mode))
            assertFalse(nav.hasNext(last, mode))
            assertEquals(QueueStepPreview.AtLast, nav.previewStep(last, mode, 1))
        }

        assertEquals(1, nav.peekNextAutoIndex(first, PlaybackEndBehavior.AUTO_NEXT))
        assertNull(nav.peekNextAutoIndex(last, PlaybackEndBehavior.AUTO_NEXT))
        assertNull(nav.peekNextAutoIndex(first, PlaybackEndBehavior.REPEAT_ONE))
        assertNull(nav.peekNextAutoIndex(first, PlaybackEndBehavior.PAUSE))
    }

    @Test
    fun `LOOP_LIST wraps modularly for manual stepping and auto-advance`() {
        val nav = PlaybackQueueNavigator(Random(42))
        val q0 = sampleQueue(count = 4, currentIndex = 0)
        val q3 = q0.copy(currentIndex = 3)

        assertTrue(nav.hasPrevious(q0, PlaybackEndBehavior.LOOP_LIST))
        assertTrue(nav.hasNext(q0, PlaybackEndBehavior.LOOP_LIST))
        assertTrue(nav.hasPrevious(q3, PlaybackEndBehavior.LOOP_LIST))
        assertTrue(nav.hasNext(q3, PlaybackEndBehavior.LOOP_LIST))

        assertEquals(1, nav.peekNextAutoIndex(q0, PlaybackEndBehavior.LOOP_LIST))
        assertEquals(0, nav.peekNextAutoIndex(q3, PlaybackEndBehavior.LOOP_LIST))

        assertEquals(QueueStepPreview.Target(3), nav.previewStep(q0, PlaybackEndBehavior.LOOP_LIST, -1))
        assertEquals(QueueStepPreview.Target(2), nav.previewStep(q3, PlaybackEndBehavior.LOOP_LIST, -1))
        assertEquals(2, nav.commitPreview(q0.copy(currentIndex = 2), PlaybackEndBehavior.LOOP_LIST))

        assertEquals(QueueStepPreview.Target(0), nav.previewStep(q3, PlaybackEndBehavior.LOOP_LIST, 1))
        assertEquals(0, nav.commitPreview(q0, PlaybackEndBehavior.LOOP_LIST))
    }

    @Test
    fun `SHUFFLE anchors current episode covers full round without repeats and avoids consecutive duplicates across rounds`() {
        val nav = PlaybackQueueNavigator(Random(42))
        var q = sampleQueue(count = 5, currentIndex = 2)
        nav.syncQueue(q, PlaybackEndBehavior.SHUFFLE)
        assertFalse(nav.hasPrevious(q, PlaybackEndBehavior.SHUFFLE))
        assertTrue(nav.hasNext(q, PlaybackEndBehavior.SHUFFLE))
        assertEquals(QueueStepPreview.AtFirst, nav.previewStep(q, PlaybackEndBehavior.SHUFFLE, -1))

        val round1 = mutableListOf(q.currentIndex)
        repeat(4) {
            val step = nav.previewStep(q, PlaybackEndBehavior.SHUFFLE, 1) as QueueStepPreview.Target
            val committed = nav.commitPreview(q.copy(currentIndex = step.index), PlaybackEndBehavior.SHUFFLE)
            assertEquals(step.index, committed)
            q = q.copy(currentIndex = step.index)
            round1 += step.index
        }
        assertEquals(2, round1.first())
        assertEquals(setOf(0, 1, 2, 3, 4), round1.toSet())
        assertEquals(5, round1.size)

        // Crossing into round 2: peekNextAutoIndex lazily appends round 2 without moving cursor and matches commitAutoAdvance
        val round1Last = round1.last()
        val peeked1 = nav.peekNextAutoIndex(q, PlaybackEndBehavior.SHUFFLE)
        val peeked2 = nav.peekNextAutoIndex(q, PlaybackEndBehavior.SHUFFLE)
        assertNotNull(peeked1)
        assertEquals(peeked1, peeked2)
        assertNotEquals(round1Last, peeked1)

        val round2 = mutableListOf<Int>()
        nav.commitAutoAdvance(q, PlaybackEndBehavior.SHUFFLE, peeked1)
        q = q.copy(currentIndex = peeked1)
        round2 += peeked1
        repeat(4) {
            val next = assertNotNull(nav.peekNextAutoIndex(q, PlaybackEndBehavior.SHUFFLE))
            nav.commitAutoAdvance(q, PlaybackEndBehavior.SHUFFLE, next)
            q = q.copy(currentIndex = next)
            round2 += next
        }
        assertEquals(setOf(0, 1, 2, 3, 4), round2.toSet())
        assertEquals(5, round2.size)

        // Verify 2-item queue never repeats across 20 round transitions
        val tinyNav = PlaybackQueueNavigator(Random(42))
        var tinyQ = sampleQueue(count = 2, currentIndex = 0)
        tinyNav.syncQueue(tinyQ, PlaybackEndBehavior.SHUFFLE)
        var prev = 0
        repeat(20) {
            val next = assertNotNull(tinyNav.peekNextAutoIndex(tinyQ, PlaybackEndBehavior.SHUFFLE))
            assertNotEquals(prev, next)
            tinyNav.commitAutoAdvance(tinyQ, PlaybackEndBehavior.SHUFFLE, next)
            tinyQ = tinyQ.copy(currentIndex = next)
            prev = next
        }
    }

    @Test
    fun `SHUFFLE back-stepping retraces deterministic history and respects maxHistory cap`() {
        val nav = PlaybackQueueNavigator(Random(42), maxHistory = 3)
        var q = sampleQueue(count = 6, currentIndex = 0)
        nav.syncQueue(q, PlaybackEndBehavior.SHUFFLE)

        val visited = mutableListOf(0)
        repeat(5) {
            val next = assertNotNull(nav.peekNextAutoIndex(q, PlaybackEndBehavior.SHUFFLE))
            nav.commitAutoAdvance(q, PlaybackEndBehavior.SHUFFLE, next)
            q = q.copy(currentIndex = next)
            visited += next
        }
        // Only the last 3 history steps before current remain after trimming
        val expectedBackTrace = listOf(visited[4], visited[3], visited[2])
        val actualBackTrace = mutableListOf<Int>()
        repeat(3) {
            assertTrue(nav.hasPrevious(q, PlaybackEndBehavior.SHUFFLE))
            val prevStep = nav.previewStep(q, PlaybackEndBehavior.SHUFFLE, -1) as QueueStepPreview.Target
            val committed = nav.commitPreview(q.copy(currentIndex = prevStep.index), PlaybackEndBehavior.SHUFFLE)
            assertEquals(prevStep.index, committed)
            q = q.copy(currentIndex = prevStep.index)
            actualBackTrace += prevStep.index
        }
        assertEquals(expectedBackTrace, actualBackTrace)
        assertFalse(nav.hasPrevious(q, PlaybackEndBehavior.SHUFFLE))
        assertEquals(QueueStepPreview.AtFirst, nav.previewStep(q, PlaybackEndBehavior.SHUFFLE, -1))
    }

    @Test
    fun `SHUFFLE onManualSelect handles both remaining-bag and already-in-history targets cleanly`() {
        val nav = PlaybackQueueNavigator(Random(42))
        val base = sampleQueue(count = 4, currentIndex = 0)
        nav.syncQueue(base, PlaybackEndBehavior.SHUFFLE)

        // Peek first remaining item, then manually jump to a DIFFERENT remaining item
        val firstAuto = assertNotNull(nav.peekNextAutoIndex(base, PlaybackEndBehavior.SHUFFLE))
        val otherRemaining = (1..3).first { it != firstAuto }
        nav.onManualSelect(base, PlaybackEndBehavior.SHUFFLE, otherRemaining)
        var q = base.copy(currentIndex = otherRemaining)

        // Stepping back goes directly to anchor 0
        val backToAnchor = nav.previewStep(q, PlaybackEndBehavior.SHUFFLE, -1) as QueueStepPreview.Target
        assertEquals(0, backToAnchor.index)
        nav.rollbackPreview()

        // Remaining bag still contains the other 2 unplayed items (without repeating otherRemaining)
        val restOfRound = mutableListOf<Int>()
        repeat(2) {
            val next = assertNotNull(nav.peekNextAutoIndex(q, PlaybackEndBehavior.SHUFFLE))
            nav.commitAutoAdvance(q, PlaybackEndBehavior.SHUFFLE, next)
            q = q.copy(currentIndex = next)
            restOfRound += next
        }
        assertEquals(setOf(0, 1, 2, 3), (listOf(0, otherRemaining) + restOfRound).toSet())

        // Now manually select index 0 (already in history): inserts at cursor+1 without deleting history
        val beforeHistoryJump = q.currentIndex
        nav.onManualSelect(q, PlaybackEndBehavior.SHUFFLE, 0)
        q = q.copy(currentIndex = 0)
        val backOne = nav.previewStep(q, PlaybackEndBehavior.SHUFFLE, -1) as QueueStepPreview.Target
        assertEquals(beforeHistoryJump, backOne.index)
        val backTwo = nav.previewStep(q.copy(currentIndex = backOne.index), PlaybackEndBehavior.SHUFFLE, -1) as QueueStepPreview.Target
        assertEquals(restOfRound.first(), backTwo.index)
        nav.rollbackPreview()
    }

    @Test
    fun `SHUFFLE previewStep followed by rollbackPreview leaves zero side effects even across round expansion`() {
        val nav = PlaybackQueueNavigator(Random(42))
        var q = sampleQueue(count = 3, currentIndex = 0)
        nav.syncQueue(q, PlaybackEndBehavior.SHUFFLE)

        // Advance to the last item of round 1 so previewStep(+1) must expand into round 2
        repeat(2) {
            val next = assertNotNull(nav.peekNextAutoIndex(q, PlaybackEndBehavior.SHUFFLE))
            nav.commitAutoAdvance(q, PlaybackEndBehavior.SHUFFLE, next)
            q = q.copy(currentIndex = next)
        }
        val beforeRollbackHasPrev = nav.hasPrevious(q, PlaybackEndBehavior.SHUFFLE)
        val p1 = nav.previewStep(q, PlaybackEndBehavior.SHUFFLE, 1) as QueueStepPreview.Target
        val p2 = nav.previewStep(q.copy(currentIndex = p1.index), PlaybackEndBehavior.SHUFFLE, 1) as QueueStepPreview.Target
        assertTrue(p2.index in 0..2)

        nav.rollbackPreview()
        assertEquals(beforeRollbackHasPrev, nav.hasPrevious(q, PlaybackEndBehavior.SHUFFLE))
        // After rollback, stepping back still lands on round1[1] (NOT p1!)
        val backAfterRollback = nav.previewStep(q, PlaybackEndBehavior.SHUFFLE, -1) as QueueStepPreview.Target
        assertNotEquals(q.currentIndex, backAfterRollback.index)
        nav.rollbackPreview()
        // Committing without an active preview returns null
        assertNull(nav.commitPreview(q, PlaybackEndBehavior.SHUFFLE))
    }

    @Test
    fun `syncQueue resets shuffle deck and history when queue identity changes asynchronously`() {
        val nav = PlaybackQueueNavigator(Random(42))
        var q1 = sampleQueue(count = 4, currentIndex = 0, prefix = "showA")
        nav.syncQueue(q1, PlaybackEndBehavior.SHUFFLE)
        val nextA = assertNotNull(nav.peekNextAutoIndex(q1, PlaybackEndBehavior.SHUFFLE))
        nav.commitAutoAdvance(q1, PlaybackEndBehavior.SHUFFLE, nextA)
        q1 = q1.copy(currentIndex = nextA)
        assertTrue(nav.hasPrevious(q1, PlaybackEndBehavior.SHUFFLE))

        // Different queue arrives (e.g. sibling rebuild or new folder)
        val q2 = sampleQueue(count = 4, currentIndex = 2, prefix = "showB")
        nav.syncQueue(q2, PlaybackEndBehavior.SHUFFLE)
        assertFalse(nav.hasPrevious(q2, PlaybackEndBehavior.SHUFFLE))
        assertEquals(QueueStepPreview.AtFirst, nav.previewStep(q2, PlaybackEndBehavior.SHUFFLE, -1))
        val nextB = assertNotNull(nav.peekNextAutoIndex(q2, PlaybackEndBehavior.SHUFFLE))
        assertNotEquals(2, nextB)
    }
}
