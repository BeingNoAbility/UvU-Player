package io.github.beingnoability.uvuplayer.smb

import android.system.ErrnoException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SmbAbortUnblockTest {

    @Test
    fun `ShutdownAwareSocketFactory abortAllSockets unblocks blocked TCP reader in milliseconds and rejects new sockets`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val accepted = CountDownLatch(1)
            val serverThread = thread(isDaemon = true) {
                runCatching {
                    server.accept().use { peer ->
                        accepted.countDown()
                        peer.getInputStream().read()
                    }
                }
            }

            val factory = ShutdownAwareSocketFactory()
            val socket = factory.createSocket("127.0.0.1", server.localPort)
            socket.soTimeout = 30_000
            assertTrue(accepted.await(3, TimeUnit.SECONDS))
            assertTrue(factory.activeSocketCountForTest() >= 1)

            val readerStarted = CountDownLatch(1)
            val readerExited = CountDownLatch(1)
            val readerThread = thread(isDaemon = true) {
                readerStarted.countDown()
                runCatching { socket.getInputStream().read() }
                readerExited.countDown()
            }
            assertTrue(readerStarted.await(2, TimeUnit.SECONDS))
            Thread.sleep(60)

            val startNs = System.nanoTime()
            factory.abortAllSockets()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

            assertTrue(readerExited.await(2, TimeUnit.SECONDS), "blocked TCP reader did not exit after abortAllSockets")
            assertTrue(elapsedMs < 2_000L, "abortAllSockets took ${elapsedMs}ms")

            assertFailsWith<IOException> {
                factory.createSocket("127.0.0.1", server.localPort)
            }
            readerThread.join(1_000)
            serverThread.join(1_000)
        }
    }

    @Test
    fun `SmbSessionRegistry aborts both in-flight openRead and blocked SmbProxyCallback onRead outside lock`() {
        val lifetimeDrained = AtomicBoolean(false)
        val registry = SmbSessionRegistry { lifetimeDrained.set(true) }

        // 1) Simulate an in-flight opening client blocked on network handshake
        val openingReleased = CountDownLatch(1)
        val openingClient = object : SmbAbortable {
            override fun abort() {
                openingReleased.countDown()
            }
        }
        registry.beginOpen(openingClient)

        // 2) Simulate an already-opened callback actively blocked inside read()
        val readEntered = CountDownLatch(1)
        val readUnblock = CountDownLatch(1)
        val fakeSource = object : SmbReadSource {
            override val size: Long = 1024L * 1024L
            override fun read(offset: Long, destination: ByteArray, size: Int): Int {
                readEntered.countDown()
                if (!readUnblock.await(10, TimeUnit.SECONDS)) {
                    throw IOException("timed out waiting for abort")
                }
                throw IOException("aborted by lock-free abort()")
            }
            override fun abort() {
                readUnblock.countDown()
            }
            override fun close() = Unit
        }

        val secondOpening = object : SmbAbortable {
            override fun abort() = Unit
        }
        registry.beginOpen(secondOpening)
        lateinit var callback: SmbProxyFileDescriptorAccess.SmbProxyCallback
        callback = SmbProxyFileDescriptorAccess.SmbProxyCallback(fakeSource) { cb ->
            registry.release(cb)
        }
        assertTrue(registry.promoteOpening(secondOpening, callback))

        val readFailure = AtomicReference<Throwable?>()
        val readFinished = CountDownLatch(1)
        val readerThread = thread(isDaemon = true) {
            try {
                callback.onRead(0L, 4096, ByteArray(4096))
            } catch (t: Throwable) {
                readFailure.set(t)
            } finally {
                readFinished.countDown()
            }
        }
        assertTrue(readEntered.await(2, TimeUnit.SECONDS))

        // Abort BEFORE closing registry (mirrors MpvPlayerEngine captureReleaseTask ordering)
        val startNs = System.nanoTime()
        registry.abortAll()
        registry.close()

        assertTrue(openingReleased.await(2, TimeUnit.SECONDS), "in-flight openRead was not aborted")
        assertTrue(readFinished.await(2, TimeUnit.SECONDS), "blocked onRead was not unblocked")
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue(elapsedMs < 2_000L, "abort took ${elapsedMs}ms")
        assertNotNull(readFailure.get(), "aborted onRead must fail with ErrnoException")
        assertTrue(readFailure.get() is ErrnoException)

        // Registry drains cleanly only after opening aborts and callback releases
        assertFalse(lifetimeDrained.get())
        registry.abortOpen(openingClient)
        assertFalse(lifetimeDrained.get())
        callback.onRelease()
        assertTrue(lifetimeDrained.get())

        readerThread.join(1_000)
    }
}
