package io.github.beingnoability.uvuplayer.smb

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue

class ShutdownAwareSocketFactoryTest {
    @Test
    fun `closing input stream unblocks soTimeout reader promptly`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val accepted = CountDownLatch(1)
            val serverThread = thread(isDaemon = true) {
                runCatching {
                    server.accept().use { peer ->
                        accepted.countDown()
                        // Hold connection open silently without sending bytes until client closes
                        peer.getInputStream().read()
                    }
                }
            }

            val factory = ShutdownAwareSocketFactory()
            factory.createSocket("127.0.0.1", server.localPort).use { socket ->
                socket.soTimeout = 15_000
                assertTrue(accepted.await(3, TimeUnit.SECONDS))

                val readerStarted = CountDownLatch(1)
                val readerExited = CountDownLatch(1)
                val readerThread = thread(isDaemon = true) {
                    readerStarted.countDown()
                    runCatching { socket.getInputStream().read() }
                    readerExited.countDown()
                }
                assertTrue(readerStarted.await(2, TimeUnit.SECONDS))
                Thread.sleep(100)

                val startNs = System.nanoTime()
                socket.getInputStream().close()
                socket.close()
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

                assertTrue(readerExited.await(2, TimeUnit.SECONDS), "reader thread remained blocked after close")
                assertTrue(elapsedMs < 2_000L, "close took ${elapsedMs}ms instead of unblocking immediately")
                readerThread.join(1_000)
            }
            serverThread.join(1_000)
        }
    }
}
