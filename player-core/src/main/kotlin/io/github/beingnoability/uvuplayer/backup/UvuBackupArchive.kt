package io.github.beingnoability.uvuplayer.backup

import android.content.Context
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.AppLanguage
import io.github.beingnoability.uvuplayer.core.platform.AppLocaleStore
import io.github.beingnoability.uvuplayer.core.player.AudioPassthroughMode
import io.github.beingnoability.uvuplayer.core.player.EnginePreference
import io.github.beingnoability.uvuplayer.core.player.TvRefreshRateMode
import io.github.beingnoability.uvuplayer.domain.PlaybackEndBehavior
import io.github.beingnoability.uvuplayer.domain.SettingBounds
import io.github.beingnoability.uvuplayer.domain.SettingsRepository
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.domain.StartupHome
import io.github.beingnoability.uvuplayer.domain.StereoDownmixMode
import io.github.beingnoability.uvuplayer.domain.ThemeMode
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.domain.WebDavSortPreset
import io.github.beingnoability.uvuplayer.domain.snapBrowserSearchDepthLimit
import io.github.beingnoability.uvuplayer.extension.ExtensionBackupData
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.extension.normalizePluginNetworkProxyUrl
import io.github.beingnoability.uvuplayer.platform.SystemFonts
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefsRepository
import io.github.beingnoability.uvuplayer.playback.FolderPlaybackPrefsRepositoryImpl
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
    val stereoDownmixMode: String = StereoDownmixMode.OFF.name,
    val audioVolumeBoostPercent: Int = 100,
    val nightAudioDrc: Boolean = false,
    val tvRefreshRateMode: String = TvRefreshRateMode.SEAMLESS_ONLY.name,
    val hwdec: String = "mediacodec",
    val audioOutput: String = "audiotrack",
    val cacheSize: Int = 64,
    val perfMonitorOverlay: Boolean = false,
    val longPressSpeed: Float = 2f,
    val doubleTapSeekSeconds: Int = SettingBounds.DOUBLE_TAP_SEEK_DEFAULT_SECONDS,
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
    val autoSkipIntro: Boolean = false,
    val autoSkipOutro: Boolean = false,
    val autoLandscapeForWideVideo: Boolean = true,
    val dynamicColor: Boolean = true,
    val themeMode: String = ThemeMode.SYSTEM.name,
    val recordPlaybackHistory: Boolean = true,
    val browserGridMode: Boolean = false,
    val startupHome: String = StartupHome.MEDIA_SOURCE.name,
    val pluginNetworkProxyUrl: String = "",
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
    val folderPlaybackPrefs: List<BackupFolderPlaybackPrefV1> = emptyList(),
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
    val folderPlaybackPrefsCount: Int = 0,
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
    private val webDavRepository: WebDavConnectionRepository,
    private val smbRepository: SmbConnectionRepository,
    private val pinnedFolderRepository: PinnedFolderRepository,
    private val playbackRecordRepository: PlaybackRecordRepository,
    private val exportExtensions: suspend (Boolean) -> Map<String, ExtensionBackupData> = { emptyMap() },
    private val importExtensions: suspend (Map<String, ExtensionBackupData>, Boolean) -> Int = { map, _ -> map.size },
    private val onLanguageApplied: (AppLanguage) -> Unit = {},
    private val progressWriter: io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter? =
        io.github.beingnoability.uvuplayer.playback.PlaybackProgressWriter.default,
    private val availableSystemFonts: () -> Set<String> = { SystemFonts.listSystemFontNames().toSet() },
    private val availableImportedFonts: () -> Pair<Set<String>, String?> = { emptySet<String>() to null },
    private val folderPlaybackPrefsRepository: FolderPlaybackPrefsRepository? = null,
) {
    suspend fun exportArchive(
        passphrase: String,
        includeSecrets: Boolean,
    ): ByteArray = withContext(Dispatchers.IO) {
        val chars = passphrase.toCharArray()
        try {
            progressWriter?.flush()
            settingsRepository.awaitLoaded()
            val s = settingsRepository.state.value
            val p = s.playback
            val sub = s.subtitle
            val b = s.browser
            val a = s.appearance
            val l = s.logging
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
            val records = if (!a.recordPlaybackHistory) {
                emptyList()
            } else {
                playbackRecordRepository.listAll().map { r ->
                    val isExternalHttp = r.source_kind.equals("EXTERNAL", ignoreCase = true) &&
                        (r.url.startsWith("http://", ignoreCase = true) || r.url.startsWith("https://", ignoreCase = true))
                    val safeUrl = if (isExternalHttp) {
                        io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy.stripUrlSecrets(r.url)
                    } else {
                        r.url
                    }
                    val safeKey = if (isExternalHttp && r.media_key.startsWith("ext:", ignoreCase = true)) {
                        "ext:$safeUrl"
                    } else {
                        r.media_key
                    }
                    BackupPlaybackRecordV1(
                        mediaKey = safeKey,
                        sourceKind = r.source_kind,
                        url = safeUrl,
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
                    opaquePayloadJson = if (a.recordPlaybackHistory) data.opaquePayloadJson else null,
                )
            }
            val payload = UvuBackupPayloadV1(
                schemaVersion = UVU_BACKUP_SCHEMA_VERSION,
                exportedAtMs = System.currentTimeMillis(),
                includeSecrets = includeSecrets,
                settings = BackupSettingsV1(
                    enginePreference = p.enginePreference.name,
                    audioPassthroughMode = p.audioPassthroughMode.name,
                    stereoDownmixMode = p.stereoDownmixMode.name,
                    audioVolumeBoostPercent = p.audioVolumeBoostPercent,
                    nightAudioDrc = p.nightAudioDrc,
                    tvRefreshRateMode = p.tvRefreshRateMode.name,
                    hwdec = p.hwdec,
                    audioOutput = p.audioOutput,
                    cacheSize = p.cacheSize,
                    perfMonitorOverlay = l.perfMonitorOverlay,
                    longPressSpeed = p.longPressSpeed,
                    doubleTapSeekSeconds = p.doubleTapSeekSeconds,
                    subtitleFont = sub.font,
                    subtitleScale = sub.scale,
                    subtitleColor = sub.color,
                    subtitleBorderSize = sub.borderSize,
                    subtitleBold = sub.bold,
                    subtitleStyleOverride = sub.styleOverride,
                    subtitlePosition = sub.position,
                    subtitleBackgroundBox = sub.backgroundBox,
                    secondarySubtitlePosition = sub.secondaryPosition,
                    secondarySubtitleScale = sub.secondaryScale,
                    hdrOverlayBrightness = sub.hdrOverlayBrightness,
                    extensionOverlayAboveSubtitles = sub.extensionOverlayAboveSubtitles,
                    autoLoadSiblingSubtitle = sub.autoLoadSiblingSubtitle,
                    subtitleLanguagePreference = sub.languagePreference,
                    defaultSubtitleTrackPattern = sub.defaultTrackPattern,
                    defaultAudioTrackPattern = p.defaultAudioTrackPattern,
                    appLanguage = a.appLanguage.tag,
                    playbackEndBehavior = p.playbackEndBehavior.name,
                    autoSkipIntro = p.autoSkipIntro,
                    autoSkipOutro = p.autoSkipOutro,
                    autoLandscapeForWideVideo = p.autoLandscapeForWideVideo,
                    dynamicColor = a.dynamicColor,
                    themeMode = a.themeMode.name,
                    recordPlaybackHistory = a.recordPlaybackHistory,
                    browserGridMode = b.gridMode,
                    startupHome = a.startupHome.name,
                    pluginNetworkProxyUrl = a.pluginNetworkProxyUrl,
                    enableLogs = l.enableLogs,
                    logLevel = l.logLevel,
                    appLogLevel = l.appLogLevel,
                    webdavSortPreset = b.sortPreset.value,
                    webdavAutoEnterSeasonFolder = b.autoEnterSeasonFolder,
                    webdavSearchDepthLimit = b.searchDepthLimit,
                ),
                webDavConnections = webDavs,
                smbConnections = smbs,
                pinnedFolders = pins,
                playbackHistory = records,
                folderPlaybackPrefs = exportFolderPlaybackPrefsForBackup(folderPlaybackPrefsRepository, a.recordPlaybackHistory),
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
        val prevLang = settingsRepository.state.value.appearance.appLanguage
        val bs = payload.settings
        val restoredLang = AppLanguage.fromStored(bs.appLanguage)
        val systemFonts = runCatching { availableSystemFonts() }.getOrDefault(emptySet())
        val (importedFontNames, importedFontDir) = runCatching { availableImportedFonts() }
            .getOrDefault(emptySet<String>() to null)
        val rawFont = bs.subtitleFont.trim().take(SettingBounds.MAX_SUBTITLE_FONT_LEN)
        settingsRepository.update { cur ->
            val curP = cur.playback
            val curSub = cur.subtitle
            val curB = cur.browser
            val curA = cur.appearance
            val curL = cur.logging
            // 跨设备恢复时导入字体目录未随备份迁移：若目标设备存在同名已导入字体则保留并补齐目录，否则匹配系统字体，均无则回退系统默认防悬挂字体名
            val (restoredFont, restoredFontDir) = when {
                rawFont.isEmpty() -> "" to null
                curSub.fontDir != null && rawFont.equals(curSub.font, ignoreCase = true) -> rawFont to curSub.fontDir
                importedFontDir != null && importedFontNames.any { it.equals(rawFont, ignoreCase = true) } ->
                    rawFont to importedFontDir
                systemFonts.any { it.equals(rawFont, ignoreCase = true) } -> rawFont to null
                else -> "" to null
            }
            cur.copy(
                playback = curP.copy(
                    enginePreference = runCatching { EnginePreference.valueOf(bs.enginePreference) }.getOrDefault(curP.enginePreference),
                    audioPassthroughMode = runCatching { AudioPassthroughMode.valueOf(bs.audioPassthroughMode) }.getOrDefault(curP.audioPassthroughMode),
                    stereoDownmixMode = parseStereoDownmixMode(bs.stereoDownmixMode, curP.stereoDownmixMode),
                    audioVolumeBoostPercent = bs.audioVolumeBoostPercent.coerceIn(
                        SettingBounds.VOLUME_BOOST_MIN_PERCENT,
                        SettingBounds.VOLUME_BOOST_MAX_PERCENT,
                    ),
                    nightAudioDrc = bs.nightAudioDrc,
                    tvRefreshRateMode = runCatching { TvRefreshRateMode.valueOf(bs.tvRefreshRateMode) }.getOrDefault(curP.tvRefreshRateMode),
                    hwdec = SettingBounds.sanitizeWhitelisted(bs.hwdec, SettingBounds.ALLOWED_HWDEC, curP.hwdec),
                    audioOutput = SettingBounds.sanitizeWhitelisted(bs.audioOutput, SettingBounds.ALLOWED_AUDIO_OUTPUT, curP.audioOutput),
                    cacheSize = bs.cacheSize.coerceIn(SettingBounds.CACHE_SIZE_MIN_MIB, SettingBounds.CACHE_SIZE_MAX_MIB),
                    playbackEndBehavior = runCatching { PlaybackEndBehavior.valueOf(bs.playbackEndBehavior) }.getOrDefault(curP.playbackEndBehavior),
                    autoSkipIntro = bs.autoSkipIntro,
                    autoSkipOutro = bs.autoSkipOutro,
                    autoLandscapeForWideVideo = bs.autoLandscapeForWideVideo,
                    longPressSpeed = SettingBounds.sanitizeFiniteFloat(
                        bs.longPressSpeed,
                        SettingBounds.LONG_PRESS_SPEED_MIN,
                        SettingBounds.LONG_PRESS_SPEED_MAX,
                        curP.longPressSpeed,
                    ),
                    doubleTapSeekSeconds = SettingBounds.sanitizeDoubleTapSeekSeconds(
                        bs.doubleTapSeekSeconds,
                        curP.doubleTapSeekSeconds,
                    ),
                    defaultAudioTrackPattern = SettingBounds.sanitizeTrackPattern(
                        bs.defaultAudioTrackPattern,
                        curP.defaultAudioTrackPattern,
                    ),
                ),
                subtitle = curSub.copy(
                    font = restoredFont,
                    fontDir = restoredFontDir,
                    scale = SettingBounds.sanitizeFiniteFloat(
                        bs.subtitleScale,
                        SettingBounds.SUBTITLE_SCALE_MIN,
                        SettingBounds.SUBTITLE_SCALE_MAX,
                        curSub.scale,
                    ),
                    color = bs.subtitleColor.takeIf { SettingBounds.HEX_COLOR_REGEX.matches(it) } ?: curSub.color,
                    borderSize = SettingBounds.sanitizeFiniteFloat(
                        bs.subtitleBorderSize,
                        SettingBounds.SUBTITLE_BORDER_MIN,
                        SettingBounds.SUBTITLE_BORDER_MAX,
                        curSub.borderSize,
                    ),
                    bold = bs.subtitleBold,
                    styleOverride = SettingBounds.sanitizeWhitelisted(
                        bs.subtitleStyleOverride,
                        SettingBounds.ALLOWED_SUBTITLE_STYLE_OVERRIDE,
                        curSub.styleOverride,
                    ),
                    position = bs.subtitlePosition.coerceIn(SettingBounds.SUBTITLE_POSITION_MIN, SettingBounds.SUBTITLE_POSITION_MAX),
                    backgroundBox = bs.subtitleBackgroundBox,
                    secondaryPosition = bs.secondarySubtitlePosition.coerceIn(
                        SettingBounds.SUBTITLE_POSITION_MIN,
                        SettingBounds.SUBTITLE_POSITION_MAX,
                    ),
                    secondaryScale = SettingBounds.sanitizeFiniteFloat(
                        bs.secondarySubtitleScale,
                        SettingBounds.SECONDARY_SUBTITLE_SCALE_MIN,
                        SettingBounds.SECONDARY_SUBTITLE_SCALE_MAX,
                        curSub.secondaryScale,
                    ),
                    hdrOverlayBrightness = SettingBounds.sanitizeFiniteFloat(
                        bs.hdrOverlayBrightness,
                        SettingBounds.HDR_OVERLAY_BRIGHTNESS_MIN,
                        SettingBounds.HDR_OVERLAY_BRIGHTNESS_MAX,
                        curSub.hdrOverlayBrightness,
                    ),
                    extensionOverlayAboveSubtitles = bs.extensionOverlayAboveSubtitles,
                    autoLoadSiblingSubtitle = bs.autoLoadSiblingSubtitle,
                    languagePreference = SettingBounds.sanitizeWhitelisted(
                        bs.subtitleLanguagePreference,
                        SettingBounds.ALLOWED_SUBTITLE_LANG_PREFS,
                        curSub.languagePreference,
                    ),
                    defaultTrackPattern = SettingBounds.sanitizeTrackPattern(
                        bs.defaultSubtitleTrackPattern,
                        curSub.defaultTrackPattern,
                    ),
                ),
                browser = curB.copy(
                    gridMode = bs.browserGridMode,
                    sortPreset = WebDavSortPreset.fromValue(bs.webdavSortPreset),
                    autoEnterSeasonFolder = bs.webdavAutoEnterSeasonFolder,
                    searchDepthLimit = snapBrowserSearchDepthLimit(bs.webdavSearchDepthLimit),
                ),
                appearance = curA.copy(
                    appLanguage = restoredLang,
                    dynamicColor = bs.dynamicColor,
                    themeMode = ThemeMode.fromStored(bs.themeMode, curA.themeMode),
                    recordPlaybackHistory = bs.recordPlaybackHistory,
                    startupHome = StartupHome.fromStored(bs.startupHome),
                    pluginNetworkProxyUrl = normalizePluginNetworkProxyUrl(bs.pluginNetworkProxyUrl) ?: curA.pluginNetworkProxyUrl,
                ),
                logging = curL.copy(
                    perfMonitorOverlay = bs.perfMonitorOverlay,
                    enableLogs = bs.enableLogs,
                    logLevel = SettingBounds.sanitizeLowercaseWhitelisted(
                        bs.logLevel,
                        SettingBounds.ALLOWED_MPV_LOG_LEVELS,
                        curL.logLevel,
                    ),
                    appLogLevel = SettingBounds.sanitizeLowercaseWhitelisted(
                        bs.appLogLevel,
                        SettingBounds.ALLOWED_APP_LOG_LEVELS,
                        curL.appLogLevel,
                    ),
                ),
            )
        }
        onLanguageApplied(restoredLang)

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
            val saved = runSuspendCatching {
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
            val saved = runSuspendCatching {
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
            runSuspendCatching {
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
                runSuspendCatching {
                    playbackRecordRepository.upsertAll(recordsToUpsert)
                    recordsToUpsert.size
                }.getOrDefault(0)
            }
            progressWriter?.runBarrier { doBatch() } ?: doBatch()
        }

        val restoredFolderPrefs = importFolderPlaybackPrefsFromBackup(
            repository = folderPlaybackPrefsRepository,
            entries = payload.folderPlaybackPrefs,
            recordPlaybackHistory = bs.recordPlaybackHistory,
        )

        // Restore installed extensions and report actual restored installed extension count
        val extMap = payload.extensions.mapValues { (_, data) ->
            ExtensionBackupData(
                schemaVersion = data.schemaVersion,
                settings = data.settings,
                secrets = if (effectiveRestoreSecrets) data.secrets else emptyMap(),
                opaquePayloadJson = if (bs.recordPlaybackHistory) data.opaquePayloadJson else null,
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
            folderPlaybackPrefsCount = restoredFolderPrefs,
        )
    }

    companion object {
        fun forContext(context: Context): UvuBackupManager {
            val app = context.applicationContext
            return UvuBackupManager(
                settingsRepository = SettingsRepositoryProvider.get(app),
                webDavRepository = WebDavConnectionRepositoryProvider.get(app),
                smbRepository = SmbConnectionRepositoryProvider.get(app),
                pinnedFolderRepository = PinnedFolderRepositoryImpl.get(app),
                playbackRecordRepository = PlaybackRecordRepositoryImpl.get(app),
                exportExtensions = { includeSecrets -> PlayerExtensionHost.exportAllBackupData(app, includeSecrets) },
                importExtensions = { map, includeSecrets -> PlayerExtensionHost.importAllBackupData(app, map, includeSecrets) },
                onLanguageApplied = { lang -> AppLocaleStore.set(app, lang) },
                availableImportedFonts = {
                    val imported = SystemFonts.listImportedFonts(app).map { it.family }.toSet()
                    imported to SystemFonts.fontDirPath(app).takeIf { imported.isNotEmpty() }
                },
                folderPlaybackPrefsRepository = FolderPlaybackPrefsRepositoryImpl.get(app),
            )
        }
    }
}
