package io.github.beingnoability.uvuplayer.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.github.beingnoability.uvuplayer.bridge.LanInterfaceCandidate
import io.github.beingnoability.uvuplayer.bridge.PureKotlinQrGenerator
import io.github.beingnoability.uvuplayer.bridge.TvBridgeCallbacks
import io.github.beingnoability.uvuplayer.bridge.TvBridgeStatus
import io.github.beingnoability.uvuplayer.bridge.TvLanQrBridgeServer
import io.github.beingnoability.uvuplayer.bridge.interfacePriority
import io.github.beingnoability.uvuplayer.bridge.isExcludedInterfaceName
import io.github.beingnoability.uvuplayer.bridge.isRfc1918Ipv4
import io.github.beingnoability.uvuplayer.core.media.ConnectionTestResult
import io.github.beingnoability.uvuplayer.core.platform.AppLanguage
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.platform.StorageBatch
import io.github.beingnoability.uvuplayer.core.platform.StorageSnapshot
import io.github.beingnoability.uvuplayer.core.security.CredentialCipher
import io.github.beingnoability.uvuplayer.core.security.PROTECTED_CREDENTIAL_PREFIX
import io.github.beingnoability.uvuplayer.core.security.redactForPublicDiagnostics
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryImpl
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.ThemeMode
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.domain.WebDavSortPreset
import io.github.beingnoability.uvuplayer.extension.ExtensionBackupData
import io.github.beingnoability.uvuplayer.playback.DatabaseAccessor
import io.github.beingnoability.uvuplayer.playback.PinnedFolderRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.UvuPureDatabase
import io.github.beingnoability.uvuplayer.smb.SmbConnectionRepository
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class BackupArchiveAndTvQrBridgeTest {

    private val testJson = Json { ignoreUnknownKeys = true }

    private class InMemoryStorage : Storage {
        private val map = LinkedHashMap<String, Any>()
        override suspend fun getString(key: String, default: String?): String? = map[key] as? String ?: default
        override suspend fun putString(key: String, value: String) { map[key] = value }
        override suspend fun getInt(key: String, default: Int): Int = map[key] as? Int ?: default
        override suspend fun putInt(key: String, value: Int) { map[key] = value }
        override suspend fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
        override suspend fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override suspend fun remove(key: String) { map.remove(key) }
        override suspend fun readSnapshot(): StorageSnapshot = StorageSnapshot(map)
    }

    private class PassthroughCipher : CredentialCipher {
        override fun protect(purpose: String, plaintext: String): String =
            PROTECTED_CREDENTIAL_PREFIX + Base64.getEncoder().encodeToString("$purpose|$plaintext".toByteArray())
        override fun unprotect(purpose: String, protectedValue: String): String {
            val raw = String(Base64.getDecoder().decode(protectedValue.removePrefix(PROTECTED_CREDENTIAL_PREFIX)))
            require(raw.startsWith("$purpose|"))
            return raw.removePrefix("$purpose|")
        }
    }

    private fun openInMemoryDb(): UvuPureDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        UvuPureDatabase.Schema.create(driver)
        return UvuPureDatabase(driver)
    }

    @Test
    fun `UvuBackupCodec encrypts and decrypts with PBKDF2+AES-GCM and rejects wrong passphrase or tampering`() {
        val payload = UvuBackupPayloadV1(
            includeSecrets = true,
            settings = BackupSettingsV1(
                appLanguage = AppLanguage.EN.tag,
                subtitlePosition = 85,
                subtitleBackgroundBox = true,
                audioVolumeBoostPercent = 150,
            ),
            webDavConnections = listOf(
                BackupWebDavConnectionV1(
                    id = "dav-1",
                    name = "NAS",
                    baseUrl = "https://nas.example.test/dav",
                    username = "alice",
                    password = "secret-password",
                    customHeaders = mapOf("User-Agent" to "CustomUA/1.0"),
                ),
            ),
        )
        // Passphrase minimum: 10 chars when includeSecrets=true, 8 chars when includeSecrets=false
        assertFailsWith<IllegalArgumentException> {
            UvuBackupCodec.encrypt(payload, "123456789".toCharArray(), iterations = 10_000)
        }
        assertFailsWith<IllegalArgumentException> {
            UvuBackupCodec.encrypt(payload.copy(includeSecrets = false), "1234567".toCharArray(), iterations = 10_000)
        }
        val struct8 = UvuBackupCodec.encrypt(payload.copy(includeSecrets = false), "12345678".toCharArray(), iterations = 10_000)
        assertFalse(UvuBackupCodec.decrypt(struct8, "12345678".toCharArray()).includeSecrets)

        val encrypted = UvuBackupCodec.encrypt(payload, "correct-horse".toCharArray(), iterations = 10_000)
        val text = String(encrypted, Charsets.UTF_8)
        assertFalse(text.contains("secret-password"), "Plaintext password must NEVER appear in encrypted archive")
        assertFalse(text.contains("nas.example.test"), "Payload must be encrypted in archive")

        val decrypted = UvuBackupCodec.decrypt(encrypted, "correct-horse".toCharArray())
        assertEquals(payload.settings, decrypted.settings)
        assertEquals("secret-password", decrypted.webDavConnections.single().password)
        assertEquals("CustomUA/1.0", decrypted.webDavConnections.single().customHeaders["User-Agent"])

        assertFailsWith<InvalidBackupPassphraseException> {
            UvuBackupCodec.decrypt(encrypted, "wrong-passphrase".toCharArray())
        }

        // Flip a character in ciphertextBase64 to test GCM tamper rejection
        val tampered = text.replace("\"iterations\":10000", "\"iterations\":10001").toByteArray(Charsets.UTF_8)
        assertFailsWith<InvalidBackupPassphraseException> {
            UvuBackupCodec.decrypt(tampered, "correct-horse".toCharArray())
        }

        assertFailsWith<CorruptedBackupArchiveException> {
            UvuBackupCodec.decrypt("not-json".toByteArray(), "correct-horse".toCharArray())
        }
    }

    @Test
    fun `UvuBackupCodec decrypt rejects oversized archive, unsupported schemaVersion, and out-of-range iterations`() {
        val passphrase = "12345678".toCharArray()
        val encrypted = UvuBackupCodec.encrypt(
            UvuBackupPayloadV1(includeSecrets = false),
            passphrase,
            iterations = 10_000,
        )
        val text = String(encrypted, Charsets.UTF_8)
        assertTrue(text.startsWith("{"), "Expected JSON envelope")
        assertTrue(text.contains("\"schemaVersion\":1"))
        assertTrue(text.contains("\"iterations\":10000"))

        assertFailsWith<CorruptedBackupArchiveException> {
            UvuBackupCodec.decrypt(ByteArray(0), passphrase)
        }

        // Valid JSON envelope padded with JSON whitespace right after '{' to exceed UVU_BACKUP_MAX_ARCHIVE_BYTES by 1 byte
        val oversized = ByteArray(UVU_BACKUP_MAX_ARCHIVE_BYTES + 1) { ' '.code.toByte() }
        oversized[0] = encrypted[0]
        encrypted.copyInto(
            destination = oversized,
            destinationOffset = oversized.size - (encrypted.size - 1),
            startIndex = 1,
        )
        assertFailsWith<CorruptedBackupArchiveException> {
            UvuBackupCodec.decrypt(oversized, passphrase)
        }

        // Unsupported schemaVersion must fail schema validation before GCM authentication
        val futureSchema = text.replace("\"schemaVersion\":1", "\"schemaVersion\":2").toByteArray(Charsets.UTF_8)
        assertFailsWith<CorruptedBackupArchiveException> {
            UvuBackupCodec.decrypt(futureSchema, passphrase)
        }
        val zeroSchema = text.replace("\"schemaVersion\":1", "\"schemaVersion\":0").toByteArray(Charsets.UTF_8)
        assertFailsWith<CorruptedBackupArchiveException> {
            UvuBackupCodec.decrypt(zeroSchema, passphrase)
        }

        // Out-of-range PBKDF2 iterations (< 10_000 and > 1_000_000) must fail KDF parameter validation
        val lowIterations = text.replace("\"iterations\":10000", "\"iterations\":5000").toByteArray(Charsets.UTF_8)
        assertFailsWith<CorruptedBackupArchiveException> {
            UvuBackupCodec.decrypt(lowIterations, passphrase)
        }
        val highIterations = text.replace("\"iterations\":10000", "\"iterations\":2000000").toByteArray(Charsets.UTF_8)
        assertFailsWith<CorruptedBackupArchiveException> {
            UvuBackupCodec.decrypt(highIterations, passphrase)
        }
    }

    @Test
    fun `UvuBackupManager round-trips full state and respects includeSecrets=false without wiping local passwords`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val cipher = PassthroughCipher()
            val db1 = openInMemoryDb()
            val storage1 = InMemoryStorage()
            val settingsRepo1 = SettingsRepositoryImpl(storage1, scope)
            val webDavRepo1 = WebDavConnectionRepository(db1, cipher)
            val smbRepo1 = SmbConnectionRepository(db1, cipher)
            val pinRepo1 = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(db1))
            val recRepo1 = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(db1))

            settingsRepo1.awaitLoaded()
            settingsRepo1.update {
                it.copy(
                    appearance = it.appearance.copy(
                        appLanguage = AppLanguage.EN,
                        themeMode = ThemeMode.DARK,
                    ),
                    playback = it.playback.copy(
                        audioVolumeBoostPercent = 160,
                    ),
                    subtitle = it.subtitle.copy(
                        backgroundBox = true,
                        secondaryPosition = 12,
                    ),
                    browser = it.browser.copy(
                        sortPreset = WebDavSortPreset.MODIFIED_DESC,
                        searchDepthLimit = 5,
                    ),
                )
            }
            webDavRepo1.add(
                WebDavConnection(
                    id = "w1",
                    name = "Cloud",
                    baseUrl = "https://cloud.example.test/dav",
                    username = "u1",
                    password = "pw1",
                    customHeaders = mapOf("X-Custom" to "tok-1"),
                ),
            )
            smbRepo1.add(
                SmbConnection(
                    id = "s1",
                    name = "LAN NAS",
                    host = "192.168.10.20",
                    share = "Videos",
                    username = "smbuser",
                    password = "smbpw",
                ),
            )
            pinRepo1.pin("SMB", "s1", "/Anime/2026", "2026 Anime")
            recRepo1.upsert(
                PlaybackRecord(
                    id = 0L,
                    media_key = "smb:s1:/Anime/ep01.mkv",
                    source_kind = "SMB",
                    url = "smb://192.168.10.20/Videos/Anime/ep01.mkv",
                    content_uri = null,
                    title = "ep01.mkv",
                    position_ms = 120_000L,
                    duration_ms = 1_440_000L,
                    watch_progress = 0.08,
                    is_completed = 0L,
                    last_played_at = 5_000L,
                ),
            )

            val extExported = ExtensionBackupData(
                schemaVersion = 1,
                settings = mapOf("danmakuEnabled" to "true"),
                secrets = mapOf("apiKey" to "ext-secret-123"),
                opaquePayloadJson = """{"manualMatches":1}""",
            )
            val manager1 = UvuBackupManager(
                settingsRepository = settingsRepo1,
                webDavRepository = webDavRepo1,
                smbRepository = smbRepo1,
                pinnedFolderRepository = pinRepo1,
                playbackRecordRepository = recRepo1,
                exportExtensions = { includeSecrets ->
                    mapOf("anime" to if (includeSecrets) extExported else extExported.copy(secrets = emptyMap()))
                },
            )

            // 1. Export WITH secrets and import into fresh DB2
            val fullArchive = manager1.exportArchive("pass123456", includeSecrets = true)

            val db2 = openInMemoryDb()
            val storage2 = InMemoryStorage()
            val settingsRepo2 = SettingsRepositoryImpl(storage2, scope)
            val webDavRepo2 = WebDavConnectionRepository(db2, cipher)
            val smbRepo2 = SmbConnectionRepository(db2, cipher)
            val pinRepo2 = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(db2))
            val recRepo2 = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(db2))
            // Seed a NEWER playback record in DB2 to verify merge preserves newer timestamp
            recRepo2.upsert(
                PlaybackRecord(
                    id = 0L,
                    media_key = "smb:s1:/Anime/ep01.mkv",
                    source_kind = "SMB",
                    url = "smb://192.168.10.20/Videos/Anime/ep01.mkv",
                    content_uri = null,
                    title = "ep01.mkv",
                    position_ms = 600_000L,
                    duration_ms = 1_440_000L,
                    watch_progress = 0.42,
                    is_completed = 0L,
                    last_played_at = 9_000L,
                ),
            )
            var importedExtSecrets: Map<String, String> = emptyMap()
            var appliedLang: AppLanguage? = null
            val manager2 = UvuBackupManager(
                settingsRepository = settingsRepo2,
                webDavRepository = webDavRepo2,
                smbRepository = smbRepo2,
                pinnedFolderRepository = pinRepo2,
                playbackRecordRepository = recRepo2,
                importExtensions = { map, _ ->
                    importedExtSecrets = map["anime"]?.secrets.orEmpty()
                    map.size
                },
                onLanguageApplied = { appliedLang = it },
            )
            val summary = manager2.importArchive(fullArchive, "pass123456", restoreSecrets = true)
            assertTrue(summary.settingsRestored)
            assertTrue(summary.languageChanged)
            assertEquals(AppLanguage.EN, appliedLang)
            assertEquals(1, summary.webDavCount)
            assertEquals(1, summary.smbCount)
            assertEquals(1, summary.pinnedFolderCount)
            assertEquals(1, summary.extensionCount)
            assertEquals(0, summary.missingCredentialsCount)
            assertEquals(160, settingsRepo2.state.value.playback.audioVolumeBoostPercent)
            assertEquals(WebDavSortPreset.MODIFIED_DESC, settingsRepo2.state.value.browser.sortPreset)
            assertEquals("pw1", webDavRepo2.loadAll().single().password)
            assertEquals("smbpw", smbRepo2.loadAll().single().password)
            assertEquals("ext-secret-123", importedExtSecrets["apiKey"])
            assertEquals(600_000L, recRepo2.getByMediaKey("smb:s1:/Anime/ep01.mkv")?.position_ms, "Newer local history must be kept")

            // 2. Export WITHOUT secrets -> re-importing into DB2 must NOT wipe existing local password!
            val structOnlyArchive = manager1.exportArchive("pass1234", includeSecrets = false)
            val decodedStruct = UvuBackupCodec.decrypt(structOnlyArchive, "pass1234".toCharArray())
            assertEquals("", decodedStruct.webDavConnections.single().password)
            assertTrue(decodedStruct.webDavConnections.single().customHeaders.isEmpty())
            assertEquals("", decodedStruct.smbConnections.single().password)
            assertTrue(decodedStruct.extensions["anime"]!!.secrets.isEmpty())

            val mergeSummary = manager2.importArchive(structOnlyArchive, "pass1234", restoreSecrets = true)
            assertEquals(0, mergeSummary.missingCredentialsCount, "Existing local servers retain passwords")
            assertEquals("pw1", webDavRepo2.loadAll().single().password, "Structure-only import must preserve existing local password")
            assertEquals("smbpw", smbRepo2.loadAll().single().password)

            // 3. Importing structure-only backup into a brand-new DB reports missingCredentialsCount for auth servers
            val db3 = openInMemoryDb()
            val storage3 = InMemoryStorage()
            val manager3 = UvuBackupManager(
                settingsRepository = SettingsRepositoryImpl(storage3, scope),
                webDavRepository = WebDavConnectionRepository(db3, cipher),
                smbRepository = SmbConnectionRepository(db3, cipher),
                pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(db3)),
                playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(db3)),
            )
            val freshSummary = manager3.importArchive(structOnlyArchive, "pass1234", restoreSecrets = true)
            assertEquals(2, freshSummary.missingCredentialsCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `PureKotlinQrGenerator encodes TV bridge LAN URL with valid finder patterns`() {
        val url = "http://192.168.10.20:48321/?t=0123456789abcdef0123456789abcdef"
        val matrix = PureKotlinQrGenerator.encode(url)
        assertTrue(matrix.size in 21..57 && (matrix.size - 17) % 4 == 0, "Unexpected QR size: ${matrix.size}")
        // Verify top-left 7x7 finder pattern outer black border & center 3x3 black square
        for (i in 0..6) {
            assertTrue(matrix[i, 0])
            assertTrue(matrix[i, 6])
            assertTrue(matrix[0, i])
            assertTrue(matrix[6, i])
        }
        assertTrue(matrix[3, 3])
        assertFalse(matrix[1, 1])
        // Determinism check
        assertEquals(matrix, PureKotlinQrGenerator.encode(url))
        assertNotEquals(matrix, PureKotlinQrGenerator.encode("$url-diff"))
    }

    @Test
    fun `LAN NIC filtering accepts RFC1918 and excludes VPN or public addresses`() {
        assertTrue(isRfc1918Ipv4(InetAddress.getByName("10.0.0.5")))
        assertTrue(isRfc1918Ipv4(InetAddress.getByName("172.16.0.1")))
        assertTrue(isRfc1918Ipv4(InetAddress.getByName("172.31.255.254")))
        assertTrue(isRfc1918Ipv4(InetAddress.getByName("192.168.10.20")))
        assertFalse(isRfc1918Ipv4(InetAddress.getByName("127.0.0.1")))
        assertFalse(isRfc1918Ipv4(InetAddress.getByName("169.254.1.1")))
        assertFalse(isRfc1918Ipv4(InetAddress.getByName("172.32.0.1")))
        assertFalse(isRfc1918Ipv4(InetAddress.getByName("8.8.8.8")))

        assertTrue(isExcludedInterfaceName("tun0"))
        assertTrue(isExcludedInterfaceName("wg0"))
        assertTrue(isExcludedInterfaceName("ppp0"))
        assertTrue(isExcludedInterfaceName("lo"))
        assertFalse(isExcludedInterfaceName("eth0"))
        assertFalse(isExcludedInterfaceName("wlan0"))
        assertTrue(interfacePriority("eth0") < interfacePriority("wlan0"))
    }

    @Test
    fun `TvLanQrBridgeServer enforces token, Cache-Control no-store, 5-strike PIN lockout, and 3-in-1 flows`() {
        val savedWebDavs = CopyOnWriteArrayList<WebDavConnection>()
        val importedPayloads = CopyOnWriteArrayList<ByteArray>()
        val dummyCallbacks = object : TvBridgeCallbacks {
            override suspend fun testWebDav(connection: WebDavConnection) = ConnectionTestResult.Success
            override suspend fun saveWebDav(connection: WebDavConnection) { savedWebDavs += connection }
            override suspend fun testSmb(connection: SmbConnection) = ConnectionTestResult.Success
            override suspend fun saveSmb(connection: SmbConnection) = Unit
            override suspend fun exportBackup(passphrase: String, includeSecrets: Boolean): ByteArray =
                UvuBackupCodec.encrypt(UvuBackupPayloadV1(includeSecrets = includeSecrets), passphrase.toCharArray(), iterations = 10_000)
            override suspend fun importBackup(archiveBytes: ByteArray, passphrase: String, restoreSecrets: Boolean): String {
                UvuBackupCodec.decrypt(archiveBytes, passphrase.toCharArray())
                importedPayloads += archiveBytes
                return "ok"
            }
            override suspend fun exportDiagnosticsZip(): ByteArray = "PK\u0003\u0004diag".toByteArray()
        }

        // Part 1: 5 wrong PIN attempts immediately lock and terminate the bridge
        TvLanQrBridgeServer(
            callbacks = dummyCallbacks,
            defaultLang = "en",
            allowLoopbackForTest = true,
            interfacesOverride = listOf(LanInterfaceCandidate("eth0", "192.168.10.20")),
        ).use { bridge ->
            // Missing token rejected
            val noTok = httpRequest("http://127.0.0.1:${bridge.port}/", "GET")
            assertEquals(403, noTok.first)

            // Valid token GET returns bilingual HTML with no-store, CSP nonce, X-Frame-Options, Referrer-Policy
            val page = httpRequest("http://127.0.0.1:${bridge.port}/?t=${bridge.token}", "GET")
            assertEquals(200, page.first)
            assertTrue(page.second.contains("中 / EN"))
            assertTrue(page.third["Cache-Control"].orEmpty().contains("no-store"))
            assertEquals("DENY", page.third["X-Frame-Options"])
            assertEquals("no-referrer", page.third["Referrer-Policy"])
            val csp = page.third["Content-Security-Policy"].orEmpty()
            assertTrue(csp.contains("script-src 'nonce-"))
            val nonce = csp.substringAfter("script-src 'nonce-").substringBefore("'")
            assertTrue(nonce.length == 32 && page.second.contains("<script nonce=\"$nonce\">"))

            val badPin = if (bridge.pin == "000000") "999999" else "000000"
            repeat(4) {
                val r = httpRequest(
                    "http://127.0.0.1:${bridge.port}/api/diagnostics/download",
                    "POST",
                    headers = mapOf("X-UvU-Token" to bridge.token, "X-UvU-Pin" to badPin),
                    body = "{}",
                )
                assertEquals(403, r.first)
            }
            val fifth = httpRequest(
                "http://127.0.0.1:${bridge.port}/api/diagnostics/download",
                "POST",
                headers = mapOf("X-UvU-Token" to bridge.token, "X-UvU-Pin" to badPin),
                body = "{}",
            )
            assertEquals(423, fifth.first)
            assertEquals(TvBridgeStatus.LOCKED, bridge.state.value.status)
        }

        // Part 2: Valid token + PIN executes export backup, download diagnostics, and push WebDAV (auto-closing bridge)
        TvLanQrBridgeServer(
            callbacks = dummyCallbacks,
            defaultLang = "zh",
            allowLoopbackForTest = true,
            interfacesOverride = listOf(LanInterfaceCandidate("wlan0", "192.168.10.20")),
        ).use { bridge ->
            val authHeaders = mapOf(
                "Content-Type" to "application/json",
                "X-UvU-Token" to bridge.token,
                "X-UvU-Pin" to bridge.pin,
            )
            val diagRes = httpRequest("http://127.0.0.1:${bridge.port}/api/diagnostics/download", "POST", authHeaders, "{}")
            assertEquals(200, diagRes.first)
            assertTrue(diagRes.second.startsWith("PK"))
            assertTrue(diagRes.third["Cache-Control"].orEmpty().contains("no-store"))

            val expRes = httpRequest(
                "http://127.0.0.1:${bridge.port}/api/backup/export",
                "POST",
                authHeaders,
                """{"passphrase":"my-secret-pass","includeSecrets":true}""",
            )
            assertEquals(200, expRes.first)
            assertTrue(expRes.second.contains("UVUBAK1"))

            val pushRes = httpRequest(
                "http://127.0.0.1:${bridge.port}/api/push-source",
                "POST",
                authHeaders,
                """{"kind":"webdav","name":"MyNAS","baseUrl":"https://nas.local/dav","username":"u","password":"p","allowInsecureTls":true}""",
            )
            assertEquals(200, pushRes.first)
            assertEquals(1, savedWebDavs.size)
            assertEquals("MyNAS", savedWebDavs.single().name)
            assertTrue(savedWebDavs.single().allowInsecureTls)
            assertEquals(TvBridgeStatus.COMPLETED, bridge.state.value.status)
        }
    }

    @Test
    fun `TvLanQrBridgeServer rejects oversized Content-Length with 413 and expired session with 410`() {
        val dummyCallbacks = object : TvBridgeCallbacks {
            override suspend fun testWebDav(connection: WebDavConnection) = ConnectionTestResult.Success
            override suspend fun saveWebDav(connection: WebDavConnection) = Unit
            override suspend fun testSmb(connection: SmbConnection) = ConnectionTestResult.Success
            override suspend fun saveSmb(connection: SmbConnection) = Unit
            override suspend fun exportBackup(passphrase: String, includeSecrets: Boolean) = ByteArray(0)
            override suspend fun importBackup(archiveBytes: ByteArray, passphrase: String, restoreSecrets: Boolean) = "ok"
            override suspend fun exportDiagnosticsZip() = "PK\u0003\u0004diag".toByteArray()
        }

        // 1. Authenticated POST whose Content-Length exceeds MAX_REQUEST_BODY_BYTES (6 MiB) is rejected with 413
        TvLanQrBridgeServer(
            callbacks = dummyCallbacks,
            defaultLang = "en",
            allowLoopbackForTest = true,
            interfacesOverride = listOf(LanInterfaceCandidate("eth0", "192.168.10.20")),
        ).use { bridge ->
            val oversizedLength = 6 * 1024 * 1024 + 1
            val rawRequest = buildString {
                append("POST /api/push-source HTTP/1.1\r\n")
                append("Host: 127.0.0.1\r\n")
                append("Content-Type: application/json\r\n")
                append("X-UvU-Token: ").append(bridge.token).append("\r\n")
                append("X-UvU-Pin: ").append(bridge.pin).append("\r\n")
                append("Content-Length: ").append(oversizedLength).append("\r\n")
                append("\r\n")
            }.toByteArray(Charsets.ISO_8859_1)

            val statusLine = sendRawHttpStatusLine(bridge.port, rawRequest)
            assertTrue(statusLine.contains("413"), "Expected HTTP 413 for oversized Content-Length, got: $statusLine")
        }

        // 2. Session whose expiresAtMs has already elapsed rejects authenticated requests with 410 Gone
        TvLanQrBridgeServer(
            callbacks = dummyCallbacks,
            defaultLang = "en",
            ttlMs = -1_000L,
            allowLoopbackForTest = true,
            interfacesOverride = listOf(LanInterfaceCandidate("eth0", "192.168.10.20")),
        ).use { bridge ->
            val rawRequest = buildString {
                append("POST /api/diagnostics/download HTTP/1.1\r\n")
                append("Host: 127.0.0.1\r\n")
                append("Content-Type: application/json\r\n")
                append("X-UvU-Token: ").append(bridge.token).append("\r\n")
                append("X-UvU-Pin: ").append(bridge.pin).append("\r\n")
                append("Content-Length: 2\r\n")
                append("\r\n")
                append("{}")
            }.toByteArray(Charsets.ISO_8859_1)

            val statusLine = sendRawHttpStatusLine(bridge.port, rawRequest)
            assertTrue(statusLine.contains("410"), "Expected HTTP 410 for expired bridge session, got: $statusLine")
        }
    }

    @Test
    fun `redactForPublicDiagnostics strips hosts, LAN IPs, media filenames, storage and content paths`() {
        val raw = listOf(
            "WebDAV fail https://alice:secret@nas.example.test:5006/openlist/SecretAnime_01.mkv?sig=abc123",
            "SMB fail smb://bob:pw@192.168.10.20/Videos/PrivateShow/Ep02.mp4",
            "Local /storage/emulated/0/Movies/PersonalClip.mkv",
            "SAF content://com.android.externalstorage.documents/tree/primary%3AMovies",
            "Peer 10.0.0.42 connected via 172.16.8.9",
        ).joinToString("\n")
        val cleaned = redactForPublicDiagnostics(raw)
        assertFalse(cleaned.contains("alice"))
        assertFalse(cleaned.contains("secret"))
        assertFalse(cleaned.contains("nas.example.test"))
        assertFalse(cleaned.contains("SecretAnime_01"))
        assertFalse(cleaned.contains("192.168.10.20"))
        assertFalse(cleaned.contains("PrivateShow"))
        assertFalse(cleaned.contains("PersonalClip"))
        assertFalse(cleaned.contains("externalstorage"))
        assertFalse(cleaned.contains("10.0.0.42"))
        assertFalse(cleaned.contains("172.16.8.9"))
        assertTrue(cleaned.contains("https://<host>/<path>.mkv"))
        assertTrue(cleaned.contains("smb://<host>/<path>.mp4"))
        assertTrue(cleaned.contains("<storage>/<path>.mkv"))
        assertTrue(cleaned.contains("content://<redacted>"))
        assertTrue(cleaned.contains("<lan-ip>"))
    }

    @Test
    fun `UvuBackupManager skips restoring playback history when restored recordPlaybackHistory is false`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val cipher = PassthroughCipher()
            val dbSrc = openInMemoryDb()
            val storageSrc = InMemoryStorage()
            val settingsSrc = SettingsRepositoryImpl(storageSrc, scope)
            val recSrc = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(dbSrc))
            settingsSrc.awaitLoaded()
            settingsSrc.update { it.copy(appearance = it.appearance.copy(recordPlaybackHistory = false)) }
            recSrc.upsert(
                PlaybackRecord(
                    id = 0L,
                    media_key = "local:/Videos/sample.mkv",
                    source_kind = "LOCAL",
                    url = "/Videos/sample.mkv",
                    content_uri = null,
                    title = "sample.mkv",
                    position_ms = 60_000L,
                    duration_ms = 120_000L,
                    watch_progress = 0.5,
                    is_completed = 0L,
                    last_played_at = 1_700_000_000_000L,
                ),
            )
            val mgrSrc = UvuBackupManager(
                settingsRepository = settingsSrc,
                webDavRepository = WebDavConnectionRepository(dbSrc, cipher),
                smbRepository = SmbConnectionRepository(dbSrc, cipher),
                pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(dbSrc)),
                playbackRecordRepository = recSrc,
                progressWriter = null,
            )
            val archive = mgrSrc.exportArchive(passphrase = "backup-pass-1234", includeSecrets = false)
            val decrypted = UvuBackupCodec.decrypt(archive, "backup-pass-1234".toCharArray())
            assertTrue(decrypted.playbackHistory.isEmpty(), "Export with recordPlaybackHistory=false must omit history")

            // Also verify import ignores history even if archive manually carries records alongside recordPlaybackHistory=false
            val archiveWithRecords = UvuBackupCodec.encrypt(
                decrypted.copy(
                    playbackHistory = listOf(
                        BackupPlaybackRecordV1(
                            mediaKey = "local:/Videos/injected.mkv",
                            sourceKind = "LOCAL",
                            url = "/Videos/injected.mkv",
                            title = "injected.mkv",
                            positionMs = 60_000L,
                            durationMs = 120_000L,
                            watchProgress = 0.5,
                            isCompleted = 0L,
                            lastPlayedAt = 1_700_000_000_000L,
                        ),
                    ),
                ),
                "backup-pass-1234".toCharArray(),
                iterations = 10_000,
            )

            val dbDst = openInMemoryDb()
            val storageDst = InMemoryStorage()
            val settingsDst = SettingsRepositoryImpl(storageDst, scope)
            val recDst = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(dbDst))
            val mgrDst = UvuBackupManager(
                settingsRepository = settingsDst,
                webDavRepository = WebDavConnectionRepository(dbDst, cipher),
                smbRepository = SmbConnectionRepository(dbDst, cipher),
                pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(dbDst)),
                playbackRecordRepository = recDst,
                progressWriter = null,
            )
            val summary = mgrDst.importArchive(archiveWithRecords, passphrase = "backup-pass-1234", restoreSecrets = false)
            assertFalse(settingsDst.state.value.appearance.recordPlaybackHistory)
            assertEquals(0, summary.historyCount)
            assertTrue(recDst.listAll().isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `UvuBackupManager round-trips aaudio, sub lang none, appLogLevel trace, searchDepth 0, empty audio pattern, proxy, and clears missing cross-device font`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val cipher = PassthroughCipher()
            val db1 = openInMemoryDb()
            val storage1 = InMemoryStorage()
            val settings1 = SettingsRepositoryImpl(storage1, scope)
            settings1.awaitLoaded()
            settings1.update {
                it.copy(
                    playback = it.playback.copy(
                        audioOutput = "aaudio",
                        hwdec = "mediacodec-copy",
                        cacheSize = 256,
                        defaultAudioTrackPattern = "",
                    ),
                    subtitle = it.subtitle.copy(
                        languagePreference = "none",
                        font = "MissingCustomFont.ttf",
                    ),
                    browser = it.browser.copy(
                        searchDepthLimit = 0,
                        autoEnterSeasonFolder = true,
                    ),
                    appearance = it.appearance.copy(
                        pluginNetworkProxyUrl = "http://127.0.0.1:7890",
                    ),
                    logging = it.logging.copy(
                        appLogLevel = "trace",
                        logLevel = "debug",
                    ),
                )
            }
            val mgr1 = UvuBackupManager(
                settingsRepository = settings1,
                webDavRepository = WebDavConnectionRepository(db1, cipher),
                smbRepository = SmbConnectionRepository(db1, cipher),
                pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(db1)),
                playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(db1)),
                progressWriter = null,
            )
            val archive = mgr1.exportArchive("passphrase-1234", includeSecrets = false)

            // Restore into a device that only has "Roboto-Regular" system font
            val db2 = openInMemoryDb()
            val storage2 = InMemoryStorage()
            val settings2 = SettingsRepositoryImpl(storage2, scope)
            val mgr2 = UvuBackupManager(
                settingsRepository = settings2,
                webDavRepository = WebDavConnectionRepository(db2, cipher),
                smbRepository = SmbConnectionRepository(db2, cipher),
                pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(db2)),
                playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(db2)),
                progressWriter = null,
                availableSystemFonts = { setOf("Roboto-Regular") },
            )
            mgr2.importArchive(archive, "passphrase-1234", restoreSecrets = false)
            val restored = settings2.state.value
            assertEquals("aaudio", restored.playback.audioOutput)
            assertEquals("mediacodec-copy", restored.playback.hwdec)
            assertEquals(256, restored.playback.cacheSize)
            assertEquals("", restored.playback.defaultAudioTrackPattern)
            assertEquals("none", restored.subtitle.languagePreference)
            assertEquals("", restored.subtitle.font, "Missing imported font must reset to system default on cross-device restore")
            assertEquals(0, restored.browser.searchDepthLimit)
            assertTrue(restored.browser.autoEnterSeasonFolder)
            assertEquals("http://127.0.0.1:7890", restored.appearance.pluginNetworkProxyUrl)
            assertEquals("trace", restored.logging.appLogLevel)
            assertEquals("debug", restored.logging.logLevel)

            // Restore when the font IS present as a system font -> preserved
            val db3 = openInMemoryDb()
            val storage3 = InMemoryStorage()
            val settings3 = SettingsRepositoryImpl(storage3, scope)
            val mgr3 = UvuBackupManager(
                settingsRepository = settings3,
                webDavRepository = WebDavConnectionRepository(db3, cipher),
                smbRepository = SmbConnectionRepository(db3, cipher),
                pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(db3)),
                playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(db3)),
                progressWriter = null,
                availableSystemFonts = { setOf("MissingCustomFont.ttf", "Roboto-Regular") },
            )
            mgr3.importArchive(archive, "passphrase-1234", restoreSecrets = false)
            assertEquals("MissingCustomFont.ttf", settings3.state.value.subtitle.font)

            // Same-device restore when font exists in imported fonts dir (even if not currently selected) -> preserves font & fontDir
            val db4 = openInMemoryDb()
            val storage4 = InMemoryStorage()
            val settings4 = SettingsRepositoryImpl(storage4, scope)
            val mgr4 = UvuBackupManager(
                settingsRepository = settings4,
                webDavRepository = WebDavConnectionRepository(db4, cipher),
                smbRepository = SmbConnectionRepository(db4, cipher),
                pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(db4)),
                playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(db4)),
                progressWriter = null,
                availableSystemFonts = { setOf("Roboto-Regular") },
                availableImportedFonts = { setOf("MissingCustomFont.ttf") to "/data/app/subtitle_fonts" },
            )
            mgr4.importArchive(archive, "passphrase-1234", restoreSecrets = false)
            assertEquals("MissingCustomFont.ttf", settings4.state.value.subtitle.font)
            assertEquals("/data/app/subtitle_fonts", settings4.state.value.subtitle.fontDir)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `UvuBackupManager round-trips LOOP_LIST SHUFFLE doubleTapSeekSeconds and sanitizes legacy or invalid values`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val cipher = PassthroughCipher()
            // 1. Round-trip LOOP_LIST + 5s and SHUFFLE + 30s
            for ((mode, seekSec) in listOf(
                PlaybackEndBehavior.LOOP_LIST to 5,
                PlaybackEndBehavior.SHUFFLE to 30,
                PlaybackEndBehavior.AUTO_NEXT to 15,
            )) {
                val dbSrc = openInMemoryDb()
                val settingsSrc = SettingsRepositoryImpl(InMemoryStorage(), scope)
                settingsSrc.awaitLoaded()
                settingsSrc.update {
                    it.copy(
                        playback = it.playback.copy(
                            playbackEndBehavior = mode,
                            doubleTapSeekSeconds = seekSec,
                        ),
                    )
                }
                val mgrSrc = UvuBackupManager(
                    settingsRepository = settingsSrc,
                    webDavRepository = WebDavConnectionRepository(dbSrc, cipher),
                    smbRepository = SmbConnectionRepository(dbSrc, cipher),
                    pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(dbSrc)),
                    playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(dbSrc)),
                    progressWriter = null,
                )
                val archive = mgrSrc.exportArchive("passphrase-1234", includeSecrets = false)

                val dbDst = openInMemoryDb()
                val settingsDst = SettingsRepositoryImpl(InMemoryStorage(), scope)
                val mgrDst = UvuBackupManager(
                    settingsRepository = settingsDst,
                    webDavRepository = WebDavConnectionRepository(dbDst, cipher),
                    smbRepository = SmbConnectionRepository(dbDst, cipher),
                    pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(dbDst)),
                    playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(dbDst)),
                    progressWriter = null,
                )
                mgrDst.importArchive(archive, "passphrase-1234", restoreSecrets = false)
                assertEquals(mode, settingsDst.state.value.playback.playbackEndBehavior)
                assertEquals(seekSec, settingsDst.state.value.playback.doubleTapSeekSeconds)
            }

            // 2. Legacy JSON omitting doubleTapSeekSeconds defaults cleanly to 10 (no schemaVersion bump)
            val legacyDecoded = testJson.decodeFromString(
                BackupSettingsV1.serializer(),
                """{"playbackEndBehavior":"LOOP_LIST"}""",
            )
            assertEquals("LOOP_LIST", legacyDecoded.playbackEndBehavior)
            assertEquals(10, legacyDecoded.doubleTapSeekSeconds)
            assertEquals(1, UVU_BACKUP_SCHEMA_VERSION)

            // 3. Unknown enum & invalid seek sanitize safely without wiping existing valid settings
            val corruptedPayload = UvuBackupPayloadV1(
                includeSecrets = false,
                settings = BackupSettingsV1(
                    playbackEndBehavior = "UNKNOWN_FUTURE_MODE",
                    doubleTapSeekSeconds = 999,
                ),
            )
            val archiveInvalid = UvuBackupCodec.encrypt(corruptedPayload, "passphrase-1234".toCharArray(), iterations = 10_000)
            val dbSanitize = openInMemoryDb()
            val settingsSanitize = SettingsRepositoryImpl(InMemoryStorage(), scope)
            settingsSanitize.awaitLoaded()
            settingsSanitize.update {
                it.copy(
                    playback = it.playback.copy(
                        playbackEndBehavior = PlaybackEndBehavior.REPEAT_ONE,
                        doubleTapSeekSeconds = 15,
                    ),
                )
            }
            val mgrSanitize = UvuBackupManager(
                settingsRepository = settingsSanitize,
                webDavRepository = WebDavConnectionRepository(dbSanitize, cipher),
                smbRepository = SmbConnectionRepository(dbSanitize, cipher),
                pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(dbSanitize)),
                playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(dbSanitize)),
                progressWriter = null,
            )
            mgrSanitize.importArchive(archiveInvalid, "passphrase-1234", restoreSecrets = false)
            assertEquals(PlaybackEndBehavior.REPEAT_ONE, settingsSanitize.state.value.playback.playbackEndBehavior)
            assertEquals(15, settingsSanitize.state.value.playback.doubleTapSeekSeconds)

            // Invalid 0 also sanitizes to default 10 on a fresh repository
            val zeroArchive = UvuBackupCodec.encrypt(
                UvuBackupPayloadV1(includeSecrets = false, settings = BackupSettingsV1(doubleTapSeekSeconds = 0)),
                "passphrase-1234".toCharArray(),
                iterations = 10_000,
            )
            val dbFresh = openInMemoryDb()
            val settingsFresh = SettingsRepositoryImpl(InMemoryStorage(), scope)
            val mgrFresh = UvuBackupManager(
                settingsRepository = settingsFresh,
                webDavRepository = WebDavConnectionRepository(dbFresh, cipher),
                smbRepository = SmbConnectionRepository(dbFresh, cipher),
                pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(dbFresh)),
                playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(dbFresh)),
                progressWriter = null,
            )
            mgrFresh.importArchive(zeroArchive, "passphrase-1234", restoreSecrets = false)
            assertEquals(10, settingsFresh.state.value.playback.doubleTapSeekSeconds)
        } finally {
            scope.cancel()
        }
    }

    private fun sendRawHttpStatusLine(port: Int, rawRequest: ByteArray): String =
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 3_000
            val out = sock.getOutputStream()
            out.write(rawRequest)
            out.flush()
            sock.shutdownOutput()
            val input = BufferedInputStream(sock.getInputStream())
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b == -1 || b == '\n'.code) break
                if (b != '\r'.code) sb.append(b.toChar())
            }
            sb.toString()
        }

    private fun httpRequest(
        url: String,
        method: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
    ): Triple<Int, String, Map<String, String>> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 3_000
            readTimeout = 3_000
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty()
            val respHeaders = LinkedHashMap<String, String>()
            conn.headerFields.forEach { (k, v) -> if (k != null && v.isNotEmpty()) respHeaders[k] = v.first() }
            Triple(code, text, respHeaders)
        } finally {
            conn.disconnect()
        }
    }
}
