package io.github.beingnoability.uvuplayer.smb

import android.system.ErrnoException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SmbProxyCallbackErrorTest {

    private class FailingSmbSource(
        override val size: Long = 1024L,
        private val failure: Exception,
    ) : SmbReadSource {
        var closed = false
        override fun read(offset: Long, destination: ByteArray, size: Int): Int {
            throw failure
        }
        override fun close() {
            closed = true
        }
    }

    @Test
    fun `onRead translates SMB IOException into ErrnoException instead of crashing HandlerThread`() {
        var released = false
        val callback = SmbProxyFileDescriptorAccess.SmbProxyCallback(
            file = FailingSmbSource(failure = IOException("socket reset by peer")),
            onReleased = { released = true },
        )

        assertFailsWith<ErrnoException> {
            callback.onRead(0L, 64, ByteArray(64))
        }

        callback.onRelease()
        assertTrue(released)
    }

    @Test
    fun `onRead translates unexpected RuntimeException into ErrnoException`() {
        val callback = SmbProxyFileDescriptorAccess.SmbProxyCallback(
            file = FailingSmbSource(failure = IllegalStateException("smbj disconnected")),
            onReleased = {},
        )

        assertFailsWith<ErrnoException> {
            callback.onRead(128L, 32, ByteArray(32))
        }
    }

    @Test
    fun `onRead returns zero cleanly after onRelease or past EOF`() {
        val source = object : SmbReadSource {
            override val size: Long = 16L
            override fun read(offset: Long, destination: ByteArray, size: Int): Int = 4
            override fun close() = Unit
        }
        val callback = SmbProxyFileDescriptorAccess.SmbProxyCallback(source) {}

        assertEquals(0, callback.onRead(16L, 8, ByteArray(8)))
        callback.onRelease()
        assertEquals(0, callback.onRead(0L, 8, ByteArray(8)))
    }

    @Test
    fun `SmbSessionRegistry closes HandlerThread hook deterministically only after all callbacks release`() {
        var closedCount = 0
        val registry = SmbSessionRegistry { closedCount++ }

        val idleRegistry = SmbSessionRegistry { closedCount++ }
        idleRegistry.close()
        assertEquals(1, closedCount)

        val opening = object : SmbAbortable { override fun abort() = Unit }
        val cb = object : SmbAbortable { override fun abort() = Unit }
        registry.beginOpen(opening)
        assertTrue(registry.promoteOpening(opening, cb))
        registry.close()
        assertEquals(1, closedCount)

        registry.release(cb)
        assertEquals(2, closedCount)
    }
}
