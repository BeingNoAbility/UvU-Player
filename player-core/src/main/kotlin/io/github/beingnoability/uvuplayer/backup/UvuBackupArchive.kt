package io.github.beingnoability.uvuplayer.backup

import android.content.Context
import io.github.beingnoability.uvuplayer.core.platform.AppLanguage
import io.github.beingnoability.uvuplayer.core.platform.AppLocaleStore
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.domain.SettingsRepository
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.domain.SettingsState
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.StartupHome
import io.github.beingnoability.uvuplayer.domain.ThemeMode
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.domain.WebDavSortPreset
import io.github.beingnoability.uvuplayer.extension.ExtensionBackupData
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.playback.PinnedFolder
import io.github.beingnoability.uvuplayer.playback.PinnedFolderRepository
import io.github.beingnoability.uvuplayer.playback.PinnedFolderRepositoryImpl
import io.github.beingnoability.uvuplayer.playback.PlaybackRecord
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepository
import io.github.beingnoability.uvuplayer.playback.PlaybackRecordRepositoryImpl
import io.github.beingnoability.uvuplayer.smb.SmbConnectionRepository
import io.github.beingnoability.uvuplayer.smb.SmbConnectionRepositoryProvider
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionRepository
import io.github.beingnoability.uvuplayer.webdav.WebDavConnectionRepositoryProvider
import io.github.beingnoability.uvuplayer.webdav.WebDavSettingsStore
import io.github.beingnoability.uvuplayer.webdav.WebDavSettingsStoreProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

const val UVU_BACKUP_SCHEMA_VERSION: Int = 1
const val UVU_BACKUP_MAGIC: String = "UVUBAK1"
const val UVU_BACKUP_MIN_PASSPHRASE_LENGTH: Int = 8
const val UVU_BACKUP_MIN_SECRET_PASSPHRASE_LENGTH: Int = 10
private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
private const val PBKDF2_ITERATIONS = 210_000

fun minBackupPassphraseLength(includeSecrets: Boolean): Int =
    if (includeSecrets) UVU_BACKUP_MIN_SECRET_PASSPHRASE_LENGTH else UVU_BACKUP_MIN_PASSPHRASE_LENGTH
private const val AES_KEY_BITS = 256
private const val SALT_BYTES = 16
private const val IV_BYTES = 12
private const val GCM_TAG_BITS = 128
const val UVU_BACKUP_MAX_ARCHIVE_BYTES: Int = 16 * 1024 * 1024
private const val MAX_ARCHIVE_BYTES = UVU_BACKUP_MAX_ARCHIVE_BYTES
private const val MAX_DECOMPRESSED_BYTES = 16 * 1024 * 1024

class InvalidBackupPassphraseException(message: String, cause: Throwable? = null) : Exception(message, cause)
class CorruptedBackupArchiveException(message: String, cause: Throwable? = null) : Exception(message, cause)

@Serializable
data class UvuBackupEnvelope(
    val magic: String = UVU_BACKUP_MAGIC,
    val schemaVersion: Int = UVU_BACKUP_SCHEMA_VERSION,
    val kdf: String = PBKDF2_ALGORITHM,
    val iterations: Int = PBKDF2_ITERATIONS,
    val saltBase64: String,
    val ivBase64: String,
    val ciphertextBase64: String,
)

@Serializable
data class BackupSettingsV1(
    val enginePreference: String = EnginePreference.AUTO.name,
    val audioPassthroughMode: String = AudioPassthroughMode.AUTO.name,
    val audioVolumeBoostPercent: Int = 100,
    val nightAudioDrc: Boolean = false,
    val tvRefreshRateMode: String = TvRefreshRateMode.SEAMLESS_ONLY.name,
    val hwdec: String = "auto-copy",
    val audioOutput: String = "audiotrack",
    val cacheSize: Int = 64,
    val cacheSecs: Int = 20,
    val perfMonitorOverlay: Boolean = false,
    val longPressSpeed: Float = 2f,
    val subtitleFont: String = "",
    val subtitleScale: Float = 1.0f,
    val subtitleColor: String = "#FFFFFFFF",
    val subtitleBorderSize: Float = 2.0f,
    val subtitleBold: Boolean = false,
    val subtitleStyleOverride: String = "no",
    val subtitlePosition: Int = 100,
    val subtitleBackgroundBox: Boolean = false,
    val secondarySubtitlePosition: Int = 0,
    val secondarySubtitleScale: Float = 0.85f,
    val hdrOverlayBrightness: Float = 0.72f,
    val extensionOverlayAboveSubtitles: Boolean = true,
    val autoLoadSiblingSubtitle: Boolean = true,
    val subtitleLanguagePreference: String = "sc",
    val defaultSubtitleTrackPattern: String = "",
    val defaultAudioTrackPattern: String = "",
    val appLanguage: String = AppLanguage.SYSTEM.tag,
    val playbackEndBehavior: String = PlaybackEndBehavior.AUTO_NEXT.name,
    val autoLandscapeForWideVideo: Boolean = true,
    val dynamicColor: Boolean = true,
    val themeMode: String = ThemeMode.SYSTEM.name,
    val recordPlaybackHistory: Boolean = true,
    val browserGridMode: Boolean = false,
    val startupHome: String = StartupHome.MEDIA_SOURCE.name,
    val enableLogs: Boolean = false,
    val logLevel: String = "info",
    val appLogLevel: String = "info",
    val webdavSortPreset: String = WebDavSortPreset.DEFAULT.value,
    val webdavAutoEnterSeasonFolder: Boolean = false,
    val webdavSearchDepthLimit: Int = 3,
)

@Serializable
data class BackupWebDavConnectionV1(
    val id: String,
    val name: String,
    val baseUrl: String,
    val username: String = "",
    val password: String = "",
    val allowInsecureTls: Boolean = false,
    val customHeaders: Map<String, String> = emptyMap(),
)

@Serializable
data class BackupSmbConnectionV1(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 445,
    val share: String,
    val username: String = "",
    val password: String = "",
    val domain: String = "",
    val requireEncryption: Boolean = false,
)

@Serializable
data class BackupPinnedFolderV1(
    val providerId: String,
    val sourceId: String,
    val folderPath: String,
    val displayName: String,
    val createdAt: Long = 0L,
)

@Serializable
data class BackupPlaybackRecordV1(
    val mediaKey: String,
    val sourceKind: String,
    val url: String,
    val contentUri: String? = null,
    val title: String,
    val positionMs: Long,
    val durationMs: Long,
    val watchProgress: Double,
    val isCompleted: Long,
    val lastPlayedAt: Long,
)

@Serializable
data class BackupExtensionDataV1(
    val schemaVersion: Int = 1,
    val settings: Map<String, String> = emptyMap(),
    val secrets: Map<String, String> = emptyMap(),
    val opaquePayloadJson: String? = null,
)

@Serializable
data class UvuBackupPayloadV1(
    val schemaVersion: Int = UVU_BACKUP_SCHEMA_VERSION,
    val exportedAtMs: Long = System.currentTimeMillis(),
    val includeSecrets: Boolean = true,
    val settings: BackupSettingsV1 = BackupSettingsV1(),
    val webDavConnections: List<BackupWebDavConnectionV1> = emptyList(),
    val smbConnections: List<BackupSmbConnectionV1> = emptyList(),
    val pinnedFolders: List<BackupPinnedFolderV1> = emptyList(),
    val playbackHistory: List<BackupPlaybackRecordV1> = emptyList(),
    val extensions: Map<String, BackupExtensionDataV1> = emptyMap(),
)

data class BackupImportSummary(
    val settingsRestored: Boolean,
    val webDavCount: Int,
    val smbCount: Int,
    val pinnedFolderCount: Int,
    val historyCount: Int,
    val extensionCount: Int,
    val secretsIncludedInArchive: Boolean,
    val secretsRestored: Boolean,
    val languageChanged: Boolean,
    val missingCredentialsCount: Int = 0,
)

/**
 * 纯 Kotlin / JVM 口令加密备份编解码器（`schemaVersion = 1`）：
 * PBKDF2-HMAC-SHA256 (210,000 iter) + AES-256-GCM + GZIP + 16 MiB 解压防炸弹上限。
 */
object UvuBackupCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val secureRandom = SecureRandom()

    fun encrypt(
        payload: UvuBackupPayloadV1,
        passphrase: CharArray,
        iterations: Int = PBKDF2_ITERATIONS,
    ): ByteArray {
        val minLen = minBackupPassphraseLength(payload.includeSecrets)
        require(passphrase.size >= minLen) {
            "Passphrase must be at least $minLen characters"
        }
        val salt = ByteArray(SALT_BYTES).also(secureRandom::nextBytes)
        val iv = ByteArray(IV_BYTES).also(secureRandom::nextBytes)
        val keyBytes = deriveKey(passphrase, salt, iterations)
        return try {
            val plaintextJson = json.encodeToString(UvuBackupPayloadV1.serializer(), payload)
                .toByteArray(Charsets.UTF_8)
            val compressed = gzipCompress(plaintextJson)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(buildAad(UVU_BACKUP_MAGIC, UVU_BACKUP_SCHEMA_VERSION, iterations))
            val ciphertext = cipher.doFinal(compressed)
            val envelope = UvuBackupEnvelope(
                magic = UVU_BACKUP_MAGIC,
                schemaVersion = UVU_BACKUP_SCHEMA_VERSION,
                kdf = PBKDF2_ALGORITHM,
                iterations = iterations,
                saltBase64 = Base64.getEncoder().encodeToString(salt),
                ivBase64 = Base64.getEncoder().encodeToString(iv),
                ciphertextBase64 = Base64.getEncoder().encodeToString(ciphertext),
            )
            json.encodeToString(UvuBackupEnvelope.serializer(), envelope).toByteArray(Charsets.UTF_8)
        } finally {
            keyBytes.fill(0)
        }
    }

    fun decrypt(
        archiveBytes: ByteArray,
        passphrase: CharArray,
    ): UvuBackupPayloadV1 {
        if (archiveBytes.isEmpty() || archiveBytes.size > MAX_ARCHIVE_BYTES) {
            throw CorruptedBackupArchiveException("Backup archive size is invalid")
        }
        if (passphrase.isEmpty()) {
            throw InvalidBackupPassphraseException("Passphrase cannot be empty")
        }
        val envelope = try {
            json.decodeFromString(UvuBackupEnvelope.serializer(), String(archiveBytes, Charsets.UTF_8))
        } catch (t: Throwable) {
            throw CorruptedBackupArchiveException("Invalid backup archive header", t)
        }
        if (envelope.magic != UVU_BACKUP_MAGIC || envelope.schemaVersion != UVU_BACKUP_SCHEMA_VERSION) {
            throw CorruptedBackupArchiveException("Unsupported backup archive version: ${envelope.schemaVersion}")
        }
        if (envelope.kdf != PBKDF2_ALGORITHM || envelope.iterations !in 10_000..1_000_000) {
            throw CorruptedBackupArchiveException("Unsupported backup KDF parameters")
        }
        val salt = try {
            Base64.getDecoder().decode(envelope.saltBase64)
        } catch (t: Throwable) {
            throw CorruptedBackupArchiveException("Invalid backup salt", t)
        }
        val iv = try {
            Base64.getDecoder().decode(envelope.ivBase64)
        } catch (t: Throwable) {
            throw CorruptedBackupArchiveException("Invalid backup IV", t)
        }
        val ciphertext = try {
            Base64.getDecoder().decode(envelope.ciphertextBase64)
        } catch (t: Throwable) {
            throw CorruptedBackupArchiveException("Invalid backup ciphertext", t)
        }
        if (salt.size != SALT_BYTES || iv.size != IV_BYTES || ciphertext.size < 16) {
            throw CorruptedBackupArchiveException("Invalid backup cryptographic fields")
        }

        val keyBytes = deriveKey(passphrase, salt, envelope.iterations)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(buildAad(envelope.magic, envelope.schemaVersion, envelope.iterations))
            val compressed = try {
                cipher.doFinal(ciphertext)
            } catch (badTag: AEADBadTagException) {
                throw InvalidBackupPassphraseException("Incorrect passphrase or tampered archive", badTag)
            } catch (sec: GeneralSecurityException) {
                throw InvalidBackupPassphraseException("Backup decryption failed", sec)
            }
            val jsonBytes = gzipDecompressBounded(compressed, MAX_DECOMPRESSED_BYTES)
            try {
                json.decodeFromString(UvuBackupPayloadV1.serializer(), String(jsonBytes, Charsets.UTF_8))
            } catch (t: Throwable) {
                throw CorruptedBackupArchiveException("Corrupted backup payload JSON", t)
            }
        } finally {
            keyBytes.fill(0)
        }
    }

    private fun buildAad(magic: String, schemaVersion: Int, iterations: Int): ByteArray =
        "$magic|v$schemaVersion|$iterations".toByteArray(Charsets.UTF_8)

    private fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, iterations, AES_KEY_BITS)
        return try {
            SecretKeyFactory.getInstance(PBKDF2_ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun gzipCompress(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(input.size.coerceAtLeast(256))
        GZIPOutputStream(out).use { it.write(input) }
        return out.toByteArray()
    }

    private fun gzipDecompressBounded(input: ByteArray, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        try {
            GZIPInputStream(ByteArrayInputStream(input)).use { gz ->
                while (true) {
                    val read = gz.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) {
                        throw CorruptedBackupArchiveException("Backup payload exceeds safety size limit")
                    }
                    out.write(buf, 0, read)
                }
            }
        } catch (e: CorruptedBackupArchiveException) {
            throw e
        } catch (t: Throwable) {
            throw CorruptedBackupArchiveException("Backup payload decompression failed", t)
        }
        return out.toByteArray()
    }
}

/**
 * 统一应用备份/恢复协调器（覆盖全局设置、WebDAV/SMB、收藏目录、播放历史与全部已安装扩展插件）。
 */
class UvuBackupManager(
    private val settingsRepository: SettingsRepository,
    private val webDavSettingsStore: WebDavSettingsStore,
    private val webDavRepository: WebDavConnectionRepository,
    private val smbRepository: SmbConnectionRepository,
    private val pinnedFolderRepository: PinnedFolderRepository,
    private val playbackRecordRepository: PlaybackRecordRepository,
    private val exportExtensions: suspend (Boolean) -> Map<String, ExtensionBackupData> = { emptyMap() },
    private val importExtensions: suspend (Map<String, ExtensionBackupData>, Boolean) -> Int = { map, _ -> map.size },
    private val onLanguageApplied: (AppLanguage) -> Unit = {},
    private val progressWriter: io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter? =
        io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter.default,
) {
    suspend fun exportArchive(
        passphrase: String,
        includeSecrets: Boolean,
    ): ByteArray = withContext(Dispatchers.IO) {
        val chars = passphrase.toCharArray()
        try {
            progressWriter?.flush()
            settingsRepository.awaitLoaded()
            webDavSettingsStore.awaitLoaded()
            val s = settingsRepository.state.value
            val ws = webDavSettingsStore.state.value
            val webDavs = webDavRepository.loadAll().map { conn ->
                BackupWebDavConnectionV1(
                    id = conn.id,
                    name = conn.name,
                    baseUrl = conn.baseUrl,
                    username = conn.username,
                    password = if (includeSecrets && !conn.credentialUnavailable) conn.password else "",
                    allowInsecureTls = conn.allowInsecureTls,
                    customHeaders = if (includeSecrets && !conn.credentialUnavailable) conn.customHeaders else emptyMap(),
                )
            }
            val smbs = smbRepository.loadAll().map { conn ->
                BackupSmbConnectionV1(
                    id = conn.id,
                    name = conn.name,
                    host = conn.host,
                    port = conn.port,
                    share = conn.share,
                    username = conn.username,
                    password = if (includeSecrets && !conn.credentialUnavailable) conn.password else "",
                    domain = conn.domain,
                    requireEncryption = conn.requireEncryption,
                )
            }
            val pins = pinnedFolderRepository.listAll().map { pin ->
                BackupPinnedFolderV1(
                    providerId = pin.providerId,
                    sourceId = pin.sourceId,
                    folderPath = pin.folderPath,
                    displayName = pin.displayName,
                    createdAt = pin.createdAt,
                )
            }
            val records = if (!s.recordPlaybackHistory) {
                emptyList()
            } else {
                playbackRecordRepository.listAll().map { r ->
                    BackupPlaybackRecordV1(
                        mediaKey = r.media_key,
                        sourceKind = r.source_kind,
                        url = r.url,
                        contentUri = r.content_uri,
                        title = r.title,
                        positionMs = r.position_ms,
                        durationMs = r.duration_ms,
                        watchProgress = r.watch_progress,
                        isCompleted = r.is_completed,
                        lastPlayedAt = r.last_played_at,
                    )
                }
            }
            val extData = exportExtensions(includeSecrets).mapValues { (_, data) ->
                BackupExtensionDataV1(
                    schemaVersion = data.schemaVersion,
                    settings = data.settings,
                    secrets = if (includeSecrets) data.secrets else emptyMap(),
                    opaquePayloadJson = data.opaquePayloadJson,
                )
            }
            val payload = UvuBackupPayloadV1(
                schemaVersion = UVU_BACKUP_SCHEMA_VERSION,
                exportedAtMs = System.currentTimeMillis(),
                includeSecrets = includeSecrets,
                settings = BackupSettingsV1(
                    enginePreference = s.enginePreference.name,
                    audioPassthroughMode = s.audioPassthroughMode.name,
                    audioVolumeBoostPercent = s.audioVolumeBoostPercent,
                    nightAudioDrc = s.nightAudioDrc,
                    tvRefreshRateMode = s.tvRefreshRateMode.name,
                    hwdec = s.hwdec,
                    audioOutput = s.audioOutput,
                    cacheSize = s.cacheSize,
                    cacheSecs = s.cacheSecs,
                    perfMonitorOverlay = s.perfMonitorOverlay,
                    longPressSpeed = s.longPressSpeed,
                    subtitleFont = s.subtitleFont,
                    subtitleScale = s.subtitleScale,
                    subtitleColor = s.subtitleColor,
                    subtitleBorderSize = s.subtitleBorderSize,
                    subtitleBold = s.subtitleBold,
                    subtitleStyleOverride = s.subtitleStyleOverride,
                    subtitlePosition = s.subtitlePosition,
                    subtitleBackgroundBox = s.subtitleBackgroundBox,
                    secondarySubtitlePosition = s.secondarySubtitlePosition,
                    secondarySubtitleScale = s.secondarySubtitleScale,
                    hdrOverlayBrightness = s.hdrOverlayBrightness,
                    extensionOverlayAboveSubtitles = s.extensionOverlayAboveSubtitles,
                    autoLoadSiblingSubtitle = s.autoLoadSiblingSubtitle,
                    subtitleLanguagePreference = s.subtitleLanguagePreference,
                    defaultSubtitleTrackPattern = s.defaultSubtitleTrackPattern,
                    defaultAudioTrackPattern = s.defaultAudioTrackPattern,
                    appLanguage = s.appLanguage.tag,
                    playbackEndBehavior = s.playbackEndBehavior.name,
                    autoLandscapeForWideVideo = s.autoLandscapeForWideVideo,
                    dynamicColor = s.dynamicColor,
                    themeMode = s.themeMode.name,
                    recordPlaybackHistory = s.recordPlaybackHistory,
                    browserGridMode = s.browserGridMode,
                    startupHome = s.startupHome.name,
                    enableLogs = s.enableLogs,
                    logLevel = s.logLevel,
                    appLogLevel = s.appLogLevel,
                    webdavSortPreset = ws.webdavSortPreset.value,
                    webdavAutoEnterSeasonFolder = ws.webdavAutoEnterSeasonFolder,
                    webdavSearchDepthLimit = ws.webdavSearchDepthLimit,
                ),
                webDavConnections = webDavs,
                smbConnections = smbs,
                pinnedFolders = pins,
                playbackHistory = records,
                extensions = extData,
            )
            UvuBackupCodec.encrypt(payload, chars)
        } finally {
            chars.fill('\u0000')
        }
    }

    suspend fun importArchive(
        archiveBytes: ByteArray,
        passphrase: String,
        restoreSecrets: Boolean = true,
    ): BackupImportSummary = withContext(Dispatchers.IO) {
        val chars = passphrase.toCharArray()
        val payload = try {
            UvuBackupCodec.decrypt(archiveBytes, chars)
        } finally {
            chars.fill('\u0000')
        }
        val effectiveRestoreSecrets = restoreSecrets && payload.includeSecrets

        settingsRepository.awaitLoaded()
        webDavSettingsStore.awaitLoaded()
        val prevLang = settingsRepository.state.value.appLanguage
        val bs = payload.settings
        val restoredLang = AppLanguage.fromStored(bs.appLanguage)
        settingsRepository.update { cur ->
            cur.copy(
                enginePreference = runCatching { EnginePreference.valueOf(bs.enginePreference) }.getOrDefault(cur.enginePreference),
                audioPassthroughMode = runCatching { AudioPassthroughMode.valueOf(bs.audioPassthroughMode) }.getOrDefault(cur.audioPassthroughMode),
                audioVolumeBoostPercent = bs.audioVolumeBoostPercent.coerceIn(100, 200),
                nightAudioDrc = bs.nightAudioDrc,
                tvRefreshRateMode = runCatching { TvRefreshRateMode.valueOf(bs.tvRefreshRateMode) }.getOrDefault(cur.tvRefreshRateMode),
                hwdec = sanitizeWhitelisted(bs.hwdec, ALLOWED_HWDEC, cur.hwdec),
                audioOutput = sanitizeWhitelisted(bs.audioOutput, ALLOWED_AUDIO_OUTPUT, cur.audioOutput),
                cacheSize = bs.cacheSize.coerceIn(16, 512),
                cacheSecs = bs.cacheSecs.coerceIn(5, 120),
                perfMonitorOverlay = bs.perfMonitorOverlay,
                longPressSpeed = sanitizeFiniteFloat(bs.longPressSpeed, 1.25f, 4f, cur.longPressSpeed),
                subtitleFont = bs.subtitleFont.take(128),
                subtitleScale = sanitizeFiniteFloat(bs.subtitleScale, 0.5f, 2.5f, cur.subtitleScale),
                subtitleColor = bs.subtitleColor.takeIf { HEX_COLOR_REGEX.matches(it) } ?: cur.subtitleColor,
                subtitleBorderSize = sanitizeFiniteFloat(bs.subtitleBorderSize, 0f, 5f, cur.subtitleBorderSize),
                subtitleBold = bs.subtitleBold,
                subtitleStyleOverride = sanitizeWhitelisted(bs.subtitleStyleOverride, ALLOWED_SUB_OVERRIDE, cur.subtitleStyleOverride),
                subtitlePosition = bs.subtitlePosition.coerceIn(0, 100),
                subtitleBackgroundBox = bs.subtitleBackgroundBox,
                secondarySubtitlePosition = bs.secondarySubtitlePosition.coerceIn(0, 100),
                secondarySubtitleScale = sanitizeFiniteFloat(bs.secondarySubtitleScale, 0.5f, 1.5f, cur.secondarySubtitleScale),
                hdrOverlayBrightness = sanitizeFiniteFloat(bs.hdrOverlayBrightness, 0.4f, 1.0f, cur.hdrOverlayBrightness),
                extensionOverlayAboveSubtitles = bs.extensionOverlayAboveSubtitles,
                autoLoadSiblingSubtitle = bs.autoLoadSiblingSubtitle,
                subtitleLanguagePreference = sanitizeWhitelisted(bs.subtitleLanguagePreference, ALLOWED_SUB_LANG, cur.subtitleLanguagePreference),
                defaultSubtitleTrackPattern = sanitizeTrackPattern(bs.defaultSubtitleTrackPattern, cur.defaultSubtitleTrackPattern),
                defaultAudioTrackPattern = sanitizeTrackPattern(bs.defaultAudioTrackPattern, cur.defaultAudioTrackPattern),
                appLanguage = restoredLang,
                playbackEndBehavior = runCatching { PlaybackEndBehavior.valueOf(bs.playbackEndBehavior) }.getOrDefault(cur.playbackEndBehavior),
                autoLandscapeForWideVideo = bs.autoLandscapeForWideVideo,
                dynamicColor = bs.dynamicColor,
                themeMode = ThemeMode.fromStored(bs.themeMode, cur.themeMode),
                recordPlaybackHistory = bs.recordPlaybackHistory,
                browserGridMode = bs.browserGridMode,
                startupHome = StartupHome.fromStored(bs.startupHome),
                enableLogs = bs.enableLogs,
                logLevel = sanitizeWhitelisted(bs.logLevel, ALLOWED_MPV_LOG_LEVELS, cur.logLevel),
                appLogLevel = sanitizeWhitelisted(bs.appLogLevel, ALLOWED_APP_LOG_LEVELS, cur.appLogLevel),
            )
        }
        onLanguageApplied(restoredLang)

        webDavSettingsStore.update { cur ->
            cur.copy(
                webdavSortPreset = WebDavSortPreset.fromValue(bs.webdavSortPreset),
                webdavAutoEnterSeasonFolder = bs.webdavAutoEnterSeasonFolder,
                webdavSearchDepthLimit = bs.webdavSearchDepthLimit.coerceIn(1, 10),
            )
        }

        // Merge WebDAV connections by id (never overwrite an intact local ciphertext marked credentialUnavailable when restoreSecrets=false)
        val existingWebDavs = webDavRepository.loadAll().associateBy { it.id }
        var restoredWebDavs = 0
        var missingCreds = 0
        payload.webDavConnections.forEach { item ->
            val existing = existingWebDavs[item.id]
            if (!effectiveRestoreSecrets && existing != null && existing.credentialUnavailable) {
                missingCreds++
                return@forEach
            }
            val merged = WebDavConnection(
                id = item.id,
                name = item.name,
                baseUrl = item.baseUrl,
                username = item.username,
                password = if (effectiveRestoreSecrets) item.password else (existing?.password ?: ""),
                allowInsecureTls = item.allowInsecureTls,
                customHeaders = if (effectiveRestoreSecrets) item.customHeaders else (existing?.customHeaders ?: emptyMap()),
            )
            val saved = runCatching {
                if (existing != null) {
                    webDavRepository.update(merged, allowCleartext = true)
                } else {
                    webDavRepository.add(merged, allowCleartext = true)
                }
                true
            }.getOrDefault(false)
            if (saved) {
                restoredWebDavs++
                if (!effectiveRestoreSecrets && existing == null && item.username.isNotBlank()) {
                    missingCreds++
                }
            }
        }

        // Merge SMB connections by id (preserve local ciphertext when credentialUnavailable and restoreSecrets=false)
        val existingSmbs = smbRepository.loadAll().associateBy { it.id }
        var restoredSmbs = 0
        payload.smbConnections.forEach { item ->
            val existing = existingSmbs[item.id]
            if (!effectiveRestoreSecrets && existing != null && existing.credentialUnavailable) {
                missingCreds++
                return@forEach
            }
            val merged = SmbConnection(
                id = item.id,
                name = item.name,
                host = item.host,
                port = item.port.coerceIn(1, 65535),
                share = item.share,
                username = item.username,
                password = if (effectiveRestoreSecrets) item.password else (existing?.password ?: ""),
                domain = item.domain,
                requireEncryption = item.requireEncryption,
            )
            val saved = runCatching {
                if (existing != null) smbRepository.update(merged) else smbRepository.add(merged)
                true
            }.getOrDefault(false)
            if (saved) {
                restoredSmbs++
                if (!effectiveRestoreSecrets && existing == null && item.username.isNotBlank()) {
                    missingCreds++
                }
            }
        }

        // Merge pinned folders (preserve original createdAt timestamp)
        var restoredPins = 0
        payload.pinnedFolders.forEach { pin ->
            runCatching {
                pinnedFolderRepository.pin(
                    providerId = pin.providerId,
                    sourceId = pin.sourceId,
                    folderPath = pin.folderPath,
                    displayName = pin.displayName,
                    createdAt = pin.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                )
                restoredPins++
            }
        }

        // Merge playback history inside PlaybackProgressWriter barrier + single DB transaction (skip when restored history recording is disabled)
        val recordsToUpsert = if (!bs.recordPlaybackHistory) {
            emptyList()
        } else {
            payload.playbackHistory.map { rec ->
                PlaybackRecord(
                    id = 0L,
                    media_key = rec.mediaKey,
                    source_kind = rec.sourceKind,
                    url = rec.url,
                    content_uri = rec.contentUri,
                    title = rec.title,
                    position_ms = rec.positionMs.coerceAtLeast(0L),
                    duration_ms = rec.durationMs.coerceAtLeast(0L),
                    watch_progress = if (rec.watchProgress.isFinite()) rec.watchProgress.coerceIn(0.0, 1.0) else 0.0,
                    is_completed = if (rec.isCompleted != 0L) 1L else 0L,
                    last_played_at = rec.lastPlayedAt.coerceAtLeast(0L),
                )
            }
        }
        val restoredRecords = if (recordsToUpsert.isEmpty()) {
            0
        } else {
            val doBatch: suspend () -> Int = {
                runCatching {
                    playbackRecordRepository.upsertAll(recordsToUpsert)
                    recordsToUpsert.size
                }.getOrDefault(0)
            }
            progressWriter?.runBarrier { doBatch() } ?: doBatch()
        }

        // Restore installed extensions and report actual restored installed extension count
        val extMap = payload.extensions.mapValues { (_, data) ->
            ExtensionBackupData(
                schemaVersion = data.schemaVersion,
                settings = data.settings,
                secrets = if (effectiveRestoreSecrets) data.secrets else emptyMap(),
                opaquePayloadJson = data.opaquePayloadJson,
            )
        }
        val restoredExtensions = importExtensions(extMap, effectiveRestoreSecrets)

        BackupImportSummary(
            settingsRestored = true,
            webDavCount = restoredWebDavs,
            smbCount = restoredSmbs,
            pinnedFolderCount = restoredPins,
            historyCount = restoredRecords,
            extensionCount = restoredExtensions,
            secretsIncludedInArchive = payload.includeSecrets,
            secretsRestored = effectiveRestoreSecrets,
            languageChanged = prevLang != restoredLang,
            missingCredentialsCount = missingCreds,
        )
    }

    companion object {
        private val ALLOWED_HWDEC = setOf("auto-copy", "mediacodec", "mediacodec-copy", "no")
        private val ALLOWED_AUDIO_OUTPUT = setOf("audiotrack", "opensles")
        private val ALLOWED_SUB_OVERRIDE = setOf("no", "scale", "force")
        private val ALLOWED_SUB_LANG = setOf("sc", "tc", "ja", "en", "auto")
        private val ALLOWED_MPV_LOG_LEVELS = setOf("no", "fatal", "error", "warn", "info", "v", "debug", "trace")
        private val ALLOWED_APP_LOG_LEVELS = setOf("ERROR", "WARN", "INFO", "DEBUG")
        private val HEX_COLOR_REGEX = Regex("^#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$")
        private const val MAX_TRACK_PATTERN_LEN = 256

        private fun sanitizeWhitelisted(value: String, allowed: Set<String>, fallback: String): String =
            value.trim().takeIf { it in allowed } ?: fallback

        private fun sanitizeFiniteFloat(value: Float, min: Float, max: Float, fallback: Float): Float =
            if (value.isFinite()) value.coerceIn(min, max) else fallback

        private fun sanitizeTrackPattern(raw: String, fallback: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_TRACK_PATTERN_LEN) return fallback
            return if (runCatching { Regex(trimmed) }.isSuccess) trimmed else fallback
        }

        fun forContext(context: Context): UvuBackupManager {
            val app = context.applicationContext
            return UvuBackupManager(
                settingsRepository = SettingsRepositoryProvider.get(app),
                webDavSettingsStore = WebDavSettingsStoreProvider.get(app),
                webDavRepository = WebDavConnectionRepositoryProvider.get(app),
                smbRepository = SmbConnectionRepositoryProvider.get(app),
                pinnedFolderRepository = PinnedFolderRepositoryImpl.get(app),
                playbackRecordRepository = PlaybackRecordRepositoryImpl.get(app),
                exportExtensions = { includeSecrets -> PlayerExtensionHost.exportAllBackupData(app, includeSecrets) },
                importExtensions = { map, includeSecrets -> PlayerExtensionHost.importAllBackupData(app, map, includeSecrets) },
                onLanguageApplied = { lang -> AppLocaleStore.set(app, lang) },
            )
        }
    }
}
