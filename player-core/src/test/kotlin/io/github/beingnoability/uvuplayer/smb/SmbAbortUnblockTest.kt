package io.github.beingnoability.uvuplayer.smb

import io.github.beingnoability.uvuplayer.domain.SmbConnection
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertFailsWith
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
    fun `AndroidSmbClient builds valid SMBJ 3x SmbConfig with optimistic signingRequired=false`() {
        val conn = SmbConnection(
            id = "test-smb",
            name = "TestNAS",
            host = "192.0.2.1",
            share = "Media",
            username = "u",
            password = "p",
        )
        AndroidSmbClient.clearSigningCacheForTest()
        AndroidSmbClient(conn).use { /* SmbConfig.build() must not throw IllegalStateException */ }
        AndroidSmbClient.markConnectionRequiresSigning(conn)
        AndroidSmbClient(conn).use { /* signingRequired=true must also build cleanly */ }
        AndroidSmbClient.clearSigningCacheForTest()
    }
}
