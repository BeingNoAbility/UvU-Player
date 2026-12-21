package io.github.beingnoability.uvuplayer.smb

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SmbCallbackLifetimeTest {

    private fun dummyAbortable(onAbort: () -> Unit = {}): SmbAbortable = object : SmbAbortable {
        override fun abort() = onAbort()
    }

    @Test
    fun `close waits until active callback is released`() {
        var closed = false
        val opening = dummyAbortable()
        val callback = dummyAbortable()
        val registry = SmbSessionRegistry { closed = true }

        registry.beginOpen(opening)
        assertTrue(registry.promoteOpening(opening, callback))
        registry.close()
        assertFalse(closed)

        registry.release(callback)
        assertTrue(closed)
    }

    @Test
    fun `close rejects an opening that promotes later`() {
        var closeCount = 0
        val opening = dummyAbortable()
        val registry = SmbSessionRegistry { closeCount += 1 }

        registry.beginOpen(opening)
        registry.close()
        assertEquals(0, closeCount)

        assertFalse(registry.promoteOpening(opening, dummyAbortable()))
        assertEquals(1, closeCount)
        registry.close()
        assertEquals(1, closeCount)
        assertFailsWith<IllegalStateException> { registry.beginOpen(dummyAbortable()) }
    }

    @Test
    fun `aborted opening completes deferred close`() {
        var closed = false
        val opening = dummyAbortable()
        val registry = SmbSessionRegistry { closed = true }

        registry.beginOpen(opening)
        registry.close()
        registry.abortOpen(opening)

        assertTrue(closed)
    }

    @Test
    fun `abortAll invokes abort outside lock so re-entrant release from another thread never deadlocks`() {
        var closed = false
        val registry = SmbSessionRegistry { closed = true }
        val opening = dummyAbortable()
        val releaseDone = CountDownLatch(1)
        lateinit var callback: SmbAbortable
        callback = dummyAbortable {
            // Simulate another thread acquiring registry lock synchronously while abort() runs
            val helper = thread(isDaemon = true) {
                registry.release(callback)
                releaseDone.countDown()
            }
            assertTrue(releaseDone.await(2, TimeUnit.SECONDS), "abortAll must not hold lock across abort()")
            helper.join(1_000)
        }

        registry.beginOpen(opening)
        assertTrue(registry.promoteOpening(opening, callback))
        registry.close()
        registry.abortAll()

        assertTrue(closed)
    }
}
