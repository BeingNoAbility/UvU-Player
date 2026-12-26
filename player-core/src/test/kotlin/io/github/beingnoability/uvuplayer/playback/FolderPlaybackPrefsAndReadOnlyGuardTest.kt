package io.github.beingnoability.uvuplayer.playback

import android.content.Context
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.github.beingnoability.uvuplayer.backup.BackupFolderPlaybackPrefV1
import io.github.beingnoability.uvuplayer.backup.UvuBackupCodec
import io.github.beingnoability.uvuplayer.backup.UvuBackupManager
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.security.CredentialCipher
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryImpl
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.StereoDownmixMode
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.smb.SmbConnectionRepository
import io.github.beingnoability.uvuplayer.smb.SmbConnectionStore
import io.github.beingnoability.uvuplayer.ui.recent.RecentPlayViewModel
import io.github.beingnoability.uvuplayer.ui.recent.RecentPlayViewModelFactory
import io.github.beingnoability.uvuplayer.ui.source.MediaSourceViewModel
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionRepository
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionStore
import io.github.beingnoability.uvuplayer.webdav.assertReadOnlyMediaWebDavMethod
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FolderPlaybackPrefsAndReadOnlyGuardTest {

    @Test
    fun `WebDavClient runtime read-only verb guard allows read verbs and rejects all write verbs`() {
        listOf("PROPFIND", "GET", "HEAD", "OPTIONS", "get", "propfind").forEach { verb ->
            assertReadOnlyMediaWebDavMethod(HttpMethod(verb))
        }
        listOf("PUT", "DELETE", "MKCOL", "MOVE", "COPY", "PROPPATCH", "POST", "PATCH").forEach { verb ->
            assertFailsWith<IllegalArgumentException>("Expected $verb to be rejected") {
                assertReadOnlyMediaWebDavMethod(HttpMethod(verb))
            }
        }
    }

    @Test
    fun `FolderKeyResolver normalizes all protocols strips queries and rejects external intent`() {
        assertEquals(
            "webdav:c1:/Anime/Season 1",
            FolderKeyResolver.resolveForMedia("webdav:c1:/Anime/Season 1/EP01.mkv?token=secret#frag", MediaSourceKind.WEBDAV),
        )
        assertEquals(
            "webdav:c1:/",
            FolderKeyResolver.resolveForMedia("webdav:c1:/root_ep.mp4", MediaSourceKind.WEBDAV),
        )
        assertEquals(
            "smb:s9:/Media/Movies",
            FolderKeyResolver.resolveForMedia("smb:s9:/Media/Movies/movie.mkv", MediaSourceKind.SMB),
        )
        assertEquals(
            "local:saf:primary:Anime:primary:Anime/ShowA",
            FolderKeyResolver.resolveForMedia(
                "local:content://com.android.externalstorage.documents/tree/primary%3AAnime/document/primary%3AAnime%2FShowA%2Fep01.mkv",
                MediaSourceKind.LOCAL,
            ),
        )
        assertEquals(
            "local:path:/storage/emulated/0/Movies",
            FolderKeyResolver.resolveForMedia("local:file:///storage/emulated/0/Movies/ep01.mkv", MediaSourceKind.LOCAL),
        )
        assertNull(
            FolderKeyResolver.resolveForMedia("ext:https://example.com/a/b.mp4", MediaSourceKind.EXTERNAL),
        )
        assertNull(FolderKeyResolver.sanitizeFolderKey("webdav:c1:/a?token=1"))
        assertNull(FolderKeyResolver.sanitizeFolderKey("https://user:pass@host/dir"))
        assertNull(FolderKeyResolver.sanitizeFolderKey("unknown:x:/y"))
    }

    @Test
    fun `FolderPlaybackPrefsRepository enforces SQLDelight v2 CRUD newer-wins merge and incognito isolation`() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        UvuPureDatabase.Schema.create(driver)
        val db = UvuPureDatabase(driver)
        val repo = FolderPlaybackPrefsRepositoryImpl(DatabaseAccessor.fixed(db))

        try {
            val key = "webdav:c1:/Anime/Show1"
            // Incognito must neither write nor read
            repo.upsert(
                FolderPlaybackPrefs(folderKey = key, introSkipSec = 90, outroSkipSec = 85, updatedAt = 100L),
                historyEnabled = false,
            )
            assertNull(repo.get(key, historyEnabled = true))
            assertTrue(repo.listAll(historyEnabled = true).isEmpty())

            // Normal write & read
            repo.upsert(
                FolderPlaybackPrefs(
                    folderKey = key,
                    introSkipSec = 90,
                    outroSkipSec = 85,
                    audioTrackSignature = "jpn|Japanese",
                    subtitleTrackSignature = "zho|SC",
                    subDelayMs = -250,
                    aspectMode = "FIT",
                    updatedAt = 200L,
                ),
                historyEnabled = true,
            )
            assertNull(repo.get(key, historyEnabled = false))
            assertTrue(repo.listAll(historyEnabled = false).isEmpty())
            val loaded = repo.get(key, historyEnabled = true)
            assertEquals(90, loaded?.introSkipSec)
            assertEquals(-250, loaded?.subDelayMs)

            // Older timestamp must not overwrite newer
            repo.upsertAllIfNewer(
                listOf(FolderPlaybackPrefs(folderKey = key, introSkipSec = 30, updatedAt = 150L)),
                historyEnabled = true,
            )
            assertEquals(90, repo.get(key, historyEnabled = true)?.introSkipSec)

            // Newer timestamp updates cleanly
            repo.upsertAllIfNewer(
                listOf(FolderPlaybackPrefs(folderKey = key, introSkipSec = 110, outroSkipSec = 95, updatedAt = 300L)),
                historyEnabled = true,
            )
            assertEquals(110, repo.get(key, historyEnabled = true)?.introSkipSec)
            assertEquals(95, repo.get(key, historyEnabled = true)?.outroSkipSec)

            // Prefix delete cascades cleanly on media source removal
            repo.upsert(FolderPlaybackPrefs(folderKey = "smb:s1:/Keep", introSkipSec = 45, updatedAt = 100L), historyEnabled = true)
            repo.deleteByPrefix(FolderKeyResolver.webDavPrefix("c1"))
            assertNull(repo.get(key, historyEnabled = true))
            assertEquals(45, repo.get("smb:s1:/Keep", historyEnabled = true)?.introSkipSec)
        } finally {
            driver.close()
        }
    }

    @Test
    fun `deleteByPrefix performs exact case-sensitive literal prefix match with underscore and percent`() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        UvuPureDatabase.Schema.create(driver)
        val repo = FolderPlaybackPrefsRepositoryImpl(DatabaseAccessor.fixed(UvuPureDatabase(driver)))
        try {
            repo.upsert(FolderPlaybackPrefs("webdav:c_1:/Anime", introSkipSec = 90, updatedAt = 1L), historyEnabled = true)
            repo.upsert(FolderPlaybackPrefs("webdav:cX1:/Anime", introSkipSec = 91, updatedAt = 1L), historyEnabled = true)
            repo.upsert(FolderPlaybackPrefs("webdav:C_1:/Anime", introSkipSec = 92, updatedAt = 1L), historyEnabled = true)
            repo.upsert(FolderPlaybackPrefs("webdav:a%b:/Show", introSkipSec = 93, updatedAt = 1L), historyEnabled = true)
            repo.upsert(FolderPlaybackPrefs("webdav:aZZZb:/Show", introSkipSec = 94, updatedAt = 1L), historyEnabled = true)

            repo.deleteByPrefix("webdav:c_1:")
            assertNull(repo.get("webdav:c_1:/Anime", historyEnabled = true))
            assertEquals(91, repo.get("webdav:cX1:/Anime", historyEnabled = true)?.introSkipSec)
            assertEquals(92, repo.get("webdav:C_1:/Anime", historyEnabled = true)?.introSkipSec)

            repo.deleteByPrefix("webdav:a%b:")
            assertNull(repo.get("webdav:a%b:/Show", historyEnabled = true))
            assertEquals(94, repo.get("webdav:aZZZb:/Show", historyEnabled = true)?.introSkipSec)
        } finally {
            driver.close()
        }
    }

    @Test
    fun `localPrefixForSourceId and MediaSourceViewModel cascade delete LOCAL folder prefs`() = runBlocking {
        assertEquals(
            "local:saf:primary:Anime:",
            FolderKeyResolver.localPrefixForSourceId(
                "content://com.android.externalstorage.documents/tree/primary%3AAnime",
            ),
        )
        assertEquals(
            "local:saf:primary:Anime:",
            FolderKeyResolver.localPrefixForSourceId(
                "content://com.android.externalstorage.documents/tree/primary%3AAnime/document/primary%3AAnime",
            ),
        )
        assertEquals(
            "local:path:/storage/emulated/0/Movies",
            FolderKeyResolver.localPrefixForSourceId("file:///storage/emulated/0//Movies/"),
        )
        assertEquals(
            "local:path:/storage/emulated/0/Movies",
            FolderKeyResolver.localPrefixForSourceId("/storage/emulated/0/Movies/"),
        )
        assertNull(FolderKeyResolver.localPrefixForSourceId("https://example.com/movies"))

        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        UvuPureDatabase.Schema.create(driver)
        val folderRepo = FolderPlaybackPrefsRepositoryImpl(DatabaseAccessor.fixed(UvuPureDatabase(driver)))
        val vmScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            folderRepo.upsert(
                FolderPlaybackPrefs("local:saf:primary:Anime:primary:Anime/S01", introSkipSec = 85, updatedAt = 1L),
                historyEnabled = true,
            )
            folderRepo.upsert(
                FolderPlaybackPrefs("local:saf:primary:Other:primary:Other/S01", introSkipSec = 75, updatedAt = 1L),
                historyEnabled = true,
            )
            folderRepo.upsert(
                FolderPlaybackPrefs("local:path:/storage/emulated/0/Movies/ShowA", introSkipSec = 65, updatedAt = 1L),
                historyEnabled = true,
            )
            folderRepo.upsert(
                FolderPlaybackPrefs("local:path:/storage/emulated/0/Downloads", introSkipSec = 55, updatedAt = 1L),
                historyEnabled = true,
            )

            val localProvider = object : MediaSourceProvider {
                override val providerId: String = "LOCAL"
                override val displayName: String = "Local"
                override suspend fun preparePlayback(
                    context: Context,
                    request: PlaybackPrepareRequest,
                ): PreparedPlaybackTarget = PreparedPlaybackTarget(url = request.url, providerId = providerId)
            }
            val vm = MediaSourceViewModel(
                loadProvidersItems = { emptyList() },
                removeProviderItem = { _, _ -> },
                folderPrefsRepo = folderRepo,
                ioDispatcher = Dispatchers.Unconfined,
                scopeOverride = vmScope,
            )

            vm.removeItem(
                provider = localProvider,
                itemId = "content://com.android.externalstorage.documents/tree/primary%3AAnime",
                managedProviders = listOf(localProvider),
            )
            vm.uiState.first { !it.mutationInProgress }
            assertNull(folderRepo.get("local:saf:primary:Anime:primary:Anime/S01", historyEnabled = true))
            assertEquals(75, folderRepo.get("local:saf:primary:Other:primary:Other/S01", historyEnabled = true)?.introSkipSec)

            folderRepo.upsert(
                FolderPlaybackPrefs("local:path:/storage/emulated/0/Movies", introSkipSec = 42, updatedAt = 40L),
                historyEnabled = true,
            )
            folderRepo.upsert(
                FolderPlaybackPrefs("local:path:/storage/emulated/0/Movies2/ShowB", introSkipSec = 66, updatedAt = 41L),
                historyEnabled = true,
            )
            vm.removeItem(
                provider = localProvider,
                itemId = "/storage/emulated/0/Movies/",
                managedProviders = listOf(localProvider),
            )
            vm.uiState.first { !it.mutationInProgress }
            assertNull(folderRepo.get("local:path:/storage/emulated/0/Movies", historyEnabled = true))
            assertNull(folderRepo.get("local:path:/storage/emulated/0/Movies/ShowA", historyEnabled = true))
            assertEquals(66, folderRepo.get("local:path:/storage/emulated/0/Movies2/ShowB", historyEnabled = true)?.introSkipSec)
            assertEquals(55, folderRepo.get("local:path:/storage/emulated/0/Downloads", historyEnabled = true)?.introSkipSec)
        } finally {
            vmScope.cancel()
            driver.close()
        }
    }

    @Test
    fun `RecentPlayViewModel clearAll cascades deleteAll to FolderPlaybackPrefsRepository`() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        UvuPureDatabase.Schema.create(driver)
        val db = UvuPureDatabase(driver)
        val playbackRepo = PlaybackRecordRepositoryImpl.forDatabase(db)
        val folderRepo = FolderPlaybackPrefsRepositoryImpl(DatabaseAccessor.fixed(db))
        val workScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val commitScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            playbackRepo.upsert(
                PlaybackRecord(
                    id = 1L,
                    media_key = "webdav:c1:/Series/ep01.mkv",
                    source_kind = "WEBDAV",
                    url = "https://example.test/Series/ep01.mkv",
                    content_uri = null,
                    title = "ep01.mkv",
                    position_ms = 30_000L,
                    duration_ms = 120_000L,
                    watch_progress = 0.25,
                    is_completed = 0L,
                    last_played_at = 1_000L,
                ),
            )
            folderRepo.upsert(
                FolderPlaybackPrefs("webdav:c1:/Series", introSkipSec = 90, updatedAt = 1_000L),
                historyEnabled = true,
            )

            val vm = RecentPlayViewModel(
                playbackRepo = playbackRepo,
                ioDispatcher = Dispatchers.Unconfined,
                scopeOverride = workScope,
                commitScope = commitScope,
                runWriteBarrier = { it() },
                flushProgressWriter = {},
                onNotifyHistoryRemoved = {},
                onNotifyHistoryCleared = {},
                folderPrefsRepo = folderRepo,
            )
            vm.clearAll().join()
            assertTrue(playbackRepo.listAll().isEmpty())
            assertTrue(folderRepo.listAll(historyEnabled = true).isEmpty())

            // Factory explicitly passes folderPrefsRepo through
            folderRepo.upsert(
                FolderPlaybackPrefs("smb:s1:/Drama", introSkipSec = 60, updatedAt = 2_000L),
                historyEnabled = true,
            )
            val factoryVm = RecentPlayViewModelFactory(
                playbackRepo = playbackRepo,
                folderPrefsRepo = folderRepo,
            ).create(RecentPlayViewModel::class.java)
            factoryVm.clearAll().join()
            assertTrue(folderRepo.listAll(historyEnabled = true).isEmpty())
        } finally {
            workScope.cancel()
            commitScope.cancel()
            driver.close()
        }
    }

    @Test
    fun `UvuBackupManager round-trips v1_3 settings and FolderPlaybackPrefs and honors incognito`() = runBlocking {
        val driver1 = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val driver2 = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        UvuPureDatabase.Schema.create(driver1)
        UvuPureDatabase.Schema.create(driver2)
        val db1 = UvuPureDatabase(driver1)
        val db2 = UvuPureDatabase(driver2)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val settings1 = SettingsRepositoryImpl(InMemoryStorage(), scope)
            val settings2 = SettingsRepositoryImpl(InMemoryStorage(), scope)
            settings1.awaitLoaded()
            settings2.awaitLoaded()
            settings1.update {
                it.copy(
                    playback = it.playback.copy(
                        playbackEndBehavior = PlaybackEndBehavior.REPEAT_ONE,
                        stereoDownmixMode = StereoDownmixMode.DIALOGUE_BOOST,
                        autoSkipIntro = true,
                        autoSkipOutro = true,
                    ),
                )
            }
            val folderRepo1 = FolderPlaybackPrefsRepositoryImpl(DatabaseAccessor.fixed(db1))
            val folderRepo2 = FolderPlaybackPrefsRepositoryImpl(DatabaseAccessor.fixed(db2))
            folderRepo1.upsert(
                FolderPlaybackPrefs(
                    folderKey = "webdav:c1:/SeriesA",
                    introSkipSec = 88,
                    outroSkipSec = 92,
                    subDelayMs = 400,
                    updatedAt = 500L,
                ),
                historyEnabled = true,
            )
            val mgr1 = buildManager(settings1, db1, folderRepo1)
            val mgr2 = buildManager(settings2, db2, folderRepo2)

            val bytes = mgr1.exportArchive("passphrase1234", includeSecrets = false)
            val summary = mgr2.importArchive(bytes, "passphrase1234", restoreSecrets = false)
            assertEquals(1, summary.folderPlaybackPrefsCount)
            assertEquals(PlaybackEndBehavior.REPEAT_ONE, settings2.state.value.playback.playbackEndBehavior)
            assertEquals(StereoDownmixMode.DIALOGUE_BOOST, settings2.state.value.playback.stereoDownmixMode)
            assertTrue(settings2.state.value.playback.autoSkipIntro)
            assertTrue(settings2.state.value.playback.autoSkipOutro)
            assertEquals(88, folderRepo2.get("webdav:c1:/SeriesA")?.introSkipSec)

            // Incognito archive must omit folderPlaybackPrefs on export and skip on import
            settings1.update { it.copy(appearance = it.appearance.copy(recordPlaybackHistory = false)) }
            val incognitoBytes = mgr1.exportArchive("passphrase1234", includeSecrets = false)
            val decrypted = UvuBackupCodec.decrypt(incognitoBytes, "passphrase1234".toCharArray())
            assertTrue(decrypted.folderPlaybackPrefs.isEmpty())

            // Even if a crafted payload with recordPlaybackHistory=false carries folderPlaybackPrefs, import must skip
            val crafted = UvuBackupCodec.encrypt(
                decrypted.copy(
                    folderPlaybackPrefs = listOf(
                        BackupFolderPlaybackPrefV1(folderKey = "smb:s1:/Secret", introSkipSec = 60, updatedAt = 999L),
                    ),
                ),
                "passphrase1234".toCharArray(),
            )
            val summaryIncog = mgr2.importArchive(crafted, "passphrase1234", restoreSecrets = false)
            assertEquals(0, summaryIncog.folderPlaybackPrefsCount)
            assertNull(folderRepo2.get("smb:s1:/Secret", historyEnabled = true))
        } finally {
            scope.cancel()
            driver1.close()
            driver2.close()
        }
    }

    private fun buildManager(
        settings: SettingsRepositoryImpl,
        db: UvuPureDatabase,
        folderPrefs: FolderPlaybackPrefsRepository,
    ): UvuBackupManager {
        val cipher = object : CredentialCipher {
            override fun protect(purpose: String, plaintext: String): String = plaintext
            override fun unprotect(purpose: String, protectedValue: String): String = protectedValue
        }
        val webDavRepo = WebDavConnectionRepository(
            store = object : WebDavConnectionStore {
                private var list = emptyList<WebDavConnection>()
                override suspend fun loadAll(): List<WebDavConnection> = list
                override suspend fun replaceAll(connections: List<WebDavConnection>) {
                    list = connections
                }
            },
            credentialCipher = cipher,
        )
        val smbRepo = SmbConnectionRepository(
            store = object : SmbConnectionStore {
                private var list = emptyList<SmbConnection>()
                override suspend fun loadAll(): List<SmbConnection> = list
                override suspend fun replaceAll(connections: List<SmbConnection>) {
                    list = connections
                }
            },
            credentialCipher = cipher,
        )
        return UvuBackupManager(
            settingsRepository = settings,
            webDavRepository = webDavRepo,
            smbRepository = smbRepo,
            pinnedFolderRepository = PinnedFolderRepositoryImpl(DatabaseAccessor.fixed(db)),
            playbackRecordRepository = PlaybackRecordRepositoryImpl(DatabaseAccessor.fixed(db)),
            progressWriter = null,
            folderPlaybackPrefsRepository = folderPrefs,
        )
    }

    private class InMemoryStorage : Storage {
        private val map = linkedMapOf<String, Any>()
        override suspend fun getString(key: String, default: String?): String? = map[key] as? String ?: default
        override suspend fun putString(key: String, value: String) {
            map[key] = value
        }
        override suspend fun getInt(key: String, default: Int): Int = map[key] as? Int ?: default
        override suspend fun putInt(key: String, value: Int) {
            map[key] = value
        }
        override suspend fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
        override suspend fun putBoolean(key: String, value: Boolean) {
            map[key] = value
        }
        override suspend fun remove(key: String) {
            map.remove(key)
        }
    }
}
