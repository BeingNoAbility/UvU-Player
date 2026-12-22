package io.github.beingnoability.uvuplayer.extension

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.util.Crypto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.ServiceConfigurationError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamPrefixHashAndHostTest {

    @Test
    fun `streaming media window reads bounded head and negative tail offsets while preserving total file size`() = runBlocking {
        val dir = Files.createTempDirectory("uvu-hash-test").toFile()
        try {
            val file = File(dir, "sample.mkv")
            val totalSize = 300_000
            val prefixBytes = 65_536L
            val content = ByteArray(totalSize) { index -> (index % 251).toByte() }
            file.writeBytes(content)

            val expectedPrefixHex = Crypto.md5Hex(content.copyOfRange(0, prefixBytes.toInt()))
            val media = PlayableMedia(
                url = file.toURI().toString(),
                title = file.name,
                sourceKind = MediaSourceKind.LOCAL,
                contentUri = file.absolutePath,
            )

            val provider = StreamPrefixHashProvider(context = null)
            val acc = Crypto.md5Accumulator()
            val headResult = provider.streamMediaWindow(
                media = media,
                offset = 0L,
                maxBytes = prefixBytes,
            ) { buf, len -> acc.update(buf, 0, len) }

            assertNotNull(headResult)
            assertEquals(prefixBytes, headResult.bytesRead)
            assertEquals(totalSize.toLong(), headResult.totalSizeBytes)
            assertEquals(expectedPrefixHex, acc.hexDigest())

            // Negative offset reads exact tail window (e.g. OpenSubtitles 64 KiB tail)
            val tailBytes = java.io.ByteArrayOutputStream()
            val tailResult = provider.streamMediaWindow(
                media = media,
                offset = -1024L,
                maxBytes = 1024L,
            ) { buf, len -> tailBytes.write(buf, 0, len) }
            assertNotNull(tailResult)
            assertEquals(1024L, tailResult.bytesRead)
            assertEquals(totalSize.toLong(), tailResult.totalSizeBytes)
            assertTrue(content.copyOfRange(totalSize - 1024, totalSize).contentEquals(tailBytes.toByteArray()))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `Content-Range parser extracts total size cleanly`() {
        assertEquals(123456789L, StreamPrefixHashProvider.parseContentRangeTotal("bytes 0-16777215/123456789"))
        assertNull(StreamPrefixHashProvider.parseContentRangeTotal("bytes 0-1023/*"))
        assertNull(StreamPrefixHashProvider.parseContentRangeTotal("bytes 0-99"))
        assertNull(StreamPrefixHashProvider.parseContentRangeTotal("bytes 0-99/"))
        assertNull(StreamPrefixHashProvider.parseContentRangeTotal("bytes 0-99/xyz"))
        assertNull(StreamPrefixHashProvider.parseContentRangeTotal("bytes 0-10/-5"))
        assertNull(StreamPrefixHashProvider.parseContentRangeTotal(null))
    }

    private fun fakeContext(): android.content.Context = object : android.content.ContextWrapper(null) {
        override fun getApplicationContext(): android.content.Context = this
    }

    @Test
    fun `PlayerExtensionHost exposes storageCacheBuckets and deduplicates extension IDs`() = runBlocking {
        var cleared = false
        val ctx = fakeContext()
        val ext = object : PlayerExtension {
            override val id: String = "test.ext"
            override val displayName: String = "Test Extension"
            override fun storageCacheBuckets(context: android.content.Context): List<ExtensionCacheBucket> = listOf(
                ExtensionCacheBucket(
                    id = "test_bucket",
                    title = "测试缓存",
                    subtitle = "测试用桶",
                    includeInClearAll = true,
                    computeSizeBytes = { 1024L },
                    clear = { cleared = true },
                ),
            )
            override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController {
                error("not used")
            }
            @Composable
            override fun SettingsSectionContent(isTv: Boolean, showMessage: (String) -> Unit) = Unit
        }

        PlayerExtensionHost.unregister("test.ext")
        assertTrue(PlayerExtensionHost.registerIfAbsent(ext))
        assertFalse(PlayerExtensionHost.registerIfAbsent(ext))
        assertEquals(1, PlayerExtensionHost.extensions.value.count { it.id == "test.ext" })

        val registeredBuckets = PlayerExtensionHost.extensions.value.flatMap { it.storageCacheBuckets(ctx) }
        val testBucket = registeredBuckets.singleOrNull { it.id == "test_bucket" }
        assertNotNull(testBucket)
        assertTrue(testBucket.includeInClearAll)
        assertEquals(1024L, testBucket.computeSizeBytes())
        testBucket.clear()
        assertTrue(cleared)

        // pure 态：卸载后不再包含该扩展桶
        PlayerExtensionHost.unregister("test.ext")
        assertTrue(PlayerExtensionHost.extensions.value.flatMap { it.storageCacheBuckets(ctx) }.none { it.id == "test_bucket" })
    }

    @Test
    fun `sanitizeExtensionHttpHeaders strips credentials and MediaPlaybackContext toString redacts secrets`() {
        val rawHeaders = linkedMapOf(
            "Authorization" to "Basic dXNlcjpwYXNz",
            "Proxy-Authorization" to "Bearer proxy-secret",
            "Cookie" to "session=abc123",
            "X-API-Key" to "api-key-999",
            "X-Emby-Token" to "emby-secret",
            "User-Agent" to "UvU-Player/1.0",
            "Accept-Language" to "zh-CN",
        )
        val filtered = sanitizeExtensionHttpHeaders(rawHeaders)
        assertEquals(mapOf("User-Agent" to "UvU-Player/1.0", "Accept-Language" to "zh-CN"), filtered)

        val ctx = MediaPlaybackContext(
            mediaKey = "webdav:c1:/secret/ep01.mkv",
            fileName = "ep01.mkv",
            urlOrPath = "https://user:pass@nas.example.com/dav/ep01.mkv?token=abc",
            sourceKind = ExtensionSourceKind.WEBDAV,
            contentUri = "content://com.example.provider/secret-id",
            httpHeaders = mapOf("Authorization" to "Basic dXNlcjpwYXNz"),
        )
        val rendered = ctx.toString()
        assertFalse(rendered.contains("dXNlcjpwYXNz"))
        assertFalse(rendered.contains("nas.example.com"))
        assertFalse(rendered.contains("secret-id"))
        assertTrue(rendered.contains("httpHeaders=<redacted>"))
        assertTrue(rendered.contains("urlOrPath=<redacted>"))
    }

    @Test
    fun `discoverAndRegister loads ServiceLoader providers, skips malformed entries, and handles pure empty classpath`() {
        val tempDir = Files.createTempDirectory("uvu-serviceloader-test").toFile()
        try {
            PlayerExtensionHost.unregister(ServiceLoaderTestExtension.ID)
            val emptyLoader = URLClassLoader(emptyArray(), PlayerExtension::class.java.classLoader)
            val emptyLoaded = PlayerExtensionHost.discoverAndRegister(emptyLoader)
            assertTrue(emptyLoaded.isEmpty())

            val serviceFile = File(tempDir, "META-INF/services/${PlayerExtension::class.java.name}")
            serviceFile.parentFile?.mkdirs()
            serviceFile.writeText(
                """
                # comment line
                non.existent.BrokenProvider
                ${ServiceLoaderTestExtension::class.java.name}
                """.trimIndent(),
            )
            val loader = URLClassLoader(arrayOf(tempDir.toURI().toURL()), PlayerExtension::class.java.classLoader)
            val errors = mutableListOf<Throwable>()
            val discovered = PlayerExtensionHost.discoverAndRegister(loader, onError = { errors += it })
            assertEquals(listOf(ServiceLoaderTestExtension.ID), discovered.map { it.id })
            assertEquals(1, errors.size)
            assertEquals(1, PlayerExtensionHost.extensions.value.count { it.id == ServiceLoaderTestExtension.ID })

            // Second discovery must not return already-registered duplicate instances
            val secondDiscovered = PlayerExtensionHost.discoverAndRegister(loader)
            assertTrue(secondDiscovered.isEmpty())
        } finally {
            PlayerExtensionHost.unregister(ServiceLoaderTestExtension.ID)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `discoverFromIterator trips circuit breaker on repeated hasNext errors and rethrows VirtualMachineError`() {
        var hasNextAttempts = 0
        val loopingBrokenIterator = object : Iterator<PlayerExtension> {
            override fun hasNext(): Boolean {
                hasNextAttempts++
                throw ServiceConfigurationError("corrupt META-INF/services")
            }
            override fun next(): PlayerExtension = error("unreachable")
        }
        val recorded = mutableListOf<Throwable>()
        val result = PlayerExtensionHost.discoverFromIterator(loopingBrokenIterator, onError = { recorded += it })
        assertTrue(result.isEmpty())
        assertEquals(8, hasNextAttempts)
        assertEquals(8, recorded.size)

        // Differentiated recovery across LinkageError / Exception / invalid extension ID followed by valid provider
        PlayerExtensionHost.unregister("test.recovered")
        try {
            val mixedSteps = ArrayDeque<() -> PlayerExtension>(
                listOf(
                    { throw LinkageError("abi mismatch") },
                    { throw IllegalStateException("bad init") },
                    { ServiceLoaderTestExtensionWithId("Bad:InvalidId") },
                    { ServiceLoaderTestExtensionWithId("test.recovered") },
                ),
            )
            val mixedIterator = object : Iterator<PlayerExtension> {
                override fun hasNext(): Boolean = mixedSteps.isNotEmpty()
                override fun next(): PlayerExtension = mixedSteps.removeFirst().invoke()
            }
            val mixedErrors = mutableListOf<Throwable>()
            val recovered = PlayerExtensionHost.discoverFromIterator(mixedIterator, onError = { mixedErrors += it })
            assertEquals(listOf("test.recovered"), recovered.map { it.id })
            assertEquals(3, mixedErrors.size)
            assertTrue(mixedErrors[2] is IllegalArgumentException)
        } finally {
            PlayerExtensionHost.unregister("test.recovered")
        }

        // VirtualMachineError must NOT be swallowed
        val oomIterator = object : Iterator<PlayerExtension> {
            override fun hasNext(): Boolean = true
            override fun next(): PlayerExtension = throw OutOfMemoryError("fatal vm error")
        }
        assertFailsWith<OutOfMemoryError> {
            PlayerExtensionHost.discoverFromIterator(oomIterator)
        }
    }

    @Test
    fun `PlayerExtension default storageCacheBuckets returns empty list for pure contract`() {
        val ext = object : PlayerExtension {
            override val id: String = "test.default.buckets"
            override val displayName: String = "Default Buckets"
            override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController = error("unused")
            @Composable
            override fun SettingsSectionContent(isTv: Boolean, showMessage: (String) -> Unit) = Unit
        }
        assertTrue(ext.storageCacheBuckets(fakeContext()).isEmpty())
    }
}

private class ServiceLoaderTestExtensionWithId(
    override val id: String,
) : PlayerExtension {
    override val displayName: String = id
    override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController = error("not used")
    @Composable
    override fun SettingsSectionContent(isTv: Boolean, showMessage: (String) -> Unit) = Unit
}

class ServiceLoaderTestExtension : PlayerExtension {
    override val id: String = ID
    override val displayName: String = "ServiceLoader Test Extension"

    override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController {
        error("not used")
    }

    @Composable
    override fun SettingsSectionContent(isTv: Boolean, showMessage: (String) -> Unit) = Unit

    companion object {
        const val ID = "test.serviceloader.ext"
    }
}
