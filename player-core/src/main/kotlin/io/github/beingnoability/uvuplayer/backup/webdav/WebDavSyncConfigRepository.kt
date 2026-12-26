package io.github.beingnoability.uvuplayer.backup.webdav

import android.content.Context
import io.github.beingnoability.uvuplayer.backup.minBackupPassphraseLength
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.network.AppHttpTlsRuntime
import io.github.beingnoability.uvuplayer.core.platform.Storage
import io.github.beingnoability.uvuplayer.core.security.AndroidCredentialCipher
import io.github.beingnoability.uvuplayer.core.security.CredentialCipher
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress
import java.util.Locale

const val DEFAULT_SYNC_REMOTE_DIRECTORY: String = "/UvU-Player"
const val DEFAULT_SYNC_REMOTE_FILE_NAME: String = "uvu-sync.uvubak"
const val MAX_SYNC_DIRECTORY_DEPTH: Int = 4
const val SYNC_BACKUP_FILE_EXTENSION: String = ".uvubak"

const val AAD_WEBDAV_SYNC_PASSWORD: String = "backup_sync:webdav:password"
const val AAD_WEBDAV_SYNC_PASSPHRASE: String = "backup_sync:webdav:passphrase"

private val SAFE_SYNC_FILE_NAME_REGEX = Regex("^[A-Za-z0-9._-]+$")
private const val MAX_SYNC_FILE_NAME_LENGTH = 128

/**
 * App 独立 WebDAV 加密备份同步配置（与只读媒体源完全物理隔离，绝不写入 `.uvubak` 备份载荷）。
 */
data class WebDavSyncConfig(
    val baseUrl: String = "",
    val remoteDirectory: String = DEFAULT_SYNC_REMOTE_DIRECTORY,
    val remoteFileName: String = DEFAULT_SYNC_REMOTE_FILE_NAME,
    val username: String = "",
    val password: String = "",
    val rememberBackupPassphrase: Boolean = false,
    val savedBackupPassphrase: String = "",
    val allowInsecureTls: Boolean = false,
    val includeSecrets: Boolean = true,
    val lastPushAtMs: Long = 0L,
    val lastPullAtMs: Long = 0L,
    val lastRemoteEtag: String = "",
    val credentialUnavailable: Boolean = false,
    val allowCleartext: Boolean = false,
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank()

    override fun toString(): String =
        "WebDavSyncConfig(baseUrl=$baseUrl, remoteDirectory=$remoteDirectory, " +
            "remoteFileName=$remoteFileName, username=$username, password=<redacted>, " +
            "rememberBackupPassphrase=$rememberBackupPassphrase, savedBackupPassphrase=<redacted>, " +
            "allowInsecureTls=$allowInsecureTls, includeSecrets=$includeSecrets, " +
            "lastPushAtMs=$lastPushAtMs, lastPullAtMs=$lastPullAtMs, " +
            "lastRemoteEtag=$lastRemoteEtag, credentialUnavailable=$credentialUnavailable, " +
            "allowCleartext=$allowCleartext)"
}

enum class SyncTargetValidationError {
    EMPTY_URL,
    INVALID_SCHEME,
    CLEARTEXT_CONFIRMATION_REQUIRED,
    MISSING_HOST,
    USERINFO_FORBIDDEN,
    QUERY_OR_FRAGMENT_FORBIDDEN,
    CONTROL_CHAR_FORBIDDEN,
    INVALID_URL,
    INVALID_DIRECTORY,
    DIRECTORY_DEPTH_EXCEEDED,
    INVALID_FILE_NAME,
}

data class SyncTargetValidation(
    val normalizedBaseUrl: String? = null,
    val normalizedDirectory: String? = null,
    val normalizedFileName: String? = null,
    val directorySegments: List<String> = emptyList(),
    val requiresCleartextConfirmation: Boolean = false,
    val errorCode: SyncTargetValidationError? = null,
    val errorMessage: String? = null,
) {
    val isValid: Boolean
        get() = errorCode == null &&
            normalizedBaseUrl != null &&
            normalizedDirectory != null &&
            normalizedFileName != null
}

/**
 * 严格校验并规范化备份同步 WebDAV 目标（完全自包含，零媒体源包依赖）：
 * - `baseUrl`：默认强制 HTTPS，`http://` 需显式 `allowCleartext = true`；拒绝 userinfo (`user:pass@`)、`?`、`#`、控制字符与路径穿越；
 * - `remoteDirectory`：规范化斜杠，拒绝 `.`/`..`/`%2e`/`%2f`/`%5c`/`\`/控制字符/`?`/`#`，目录深度 `<= 4`；
 * - `remoteFileName`：必须匹配 `^[A-Za-z0-9._-]+$`、以 `.uvubak` 结尾、且不含 `..`。
 */
fun validateAndNormalizeSyncTarget(
    baseUrl: String,
    remoteDirectory: String = DEFAULT_SYNC_REMOTE_DIRECTORY,
    remoteFileName: String = DEFAULT_SYNC_REMOTE_FILE_NAME,
    allowCleartext: Boolean = false,
): SyncTargetValidation {
    val urlError = validateSyncBaseUrl(baseUrl, allowCleartext)
    if (urlError.errorCode != null) return urlError

    val dirResult = validateSyncRemoteDirectory(remoteDirectory)
    if (dirResult.errorCode != null) return dirResult

    val fileError = validateSyncRemoteFileName(remoteFileName)
    if (fileError != null) return fileError

    return SyncTargetValidation(
        normalizedBaseUrl = urlError.normalizedBaseUrl,
        normalizedDirectory = dirResult.normalizedDirectory,
        normalizedFileName = remoteFileName.trim(),
        directorySegments = dirResult.directorySegments,
        requiresCleartextConfirmation = urlError.requiresCleartextConfirmation,
    )
}

private fun validateSyncBaseUrl(baseUrl: String, allowCleartext: Boolean): SyncTargetValidation {
    val trimmed = baseUrl.trim()
    if (trimmed.isEmpty()) {
        return invalidTarget(SyncTargetValidationError.EMPTY_URL, "WebDAV sync URL cannot be empty")
    }
    if (containsControlOrWhitespace(trimmed)) {
        return invalidTarget(SyncTargetValidationError.CONTROL_CHAR_FORBIDDEN, "URL contains control characters or spaces")
    }
    if ('?' in trimmed || '#' in trimmed) {
        return invalidTarget(
            SyncTargetValidationError.QUERY_OR_FRAGMENT_FORBIDDEN,
            "URL cannot contain query parameters or fragments",
        )
    }

    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) {
        return invalidTarget(SyncTargetValidationError.INVALID_SCHEME, "URL must start with https:// or http://")
    }
    val rawScheme = trimmed.substring(0, schemeEnd).lowercase(Locale.US)
    if (rawScheme != "https" && rawScheme != "http") {
        return invalidTarget(SyncTargetValidationError.INVALID_SCHEME, "URL must start with https:// or http://")
    }

    val authorityStart = schemeEnd + 3
    val firstSlash = trimmed.indexOf('/', authorityStart)
    val authorityEnd = if (firstSlash >= 0) firstSlash else trimmed.length
    if (authorityStart == authorityEnd) {
        return invalidTarget(SyncTargetValidationError.MISSING_HOST, "URL is missing host or IP")
    }
    val rawAuthority = trimmed.substring(authorityStart, authorityEnd)
    if ('@' in rawAuthority) {
        return invalidTarget(
            SyncTargetValidationError.USERINFO_FORBIDDEN,
            "URL must not contain user:password@; use the credential fields instead",
        )
    }

    if (firstSlash >= 0) {
        val rawPath = trimmed.substring(firstSlash)
        if (containsForbiddenPathToken(rawPath)) {
            return invalidTarget(SyncTargetValidationError.INVALID_URL, "URL path contains forbidden traversal characters")
        }
    }

    val parsed = trimmed.toHttpUrlOrNull()
        ?: return invalidTarget(SyncTargetValidationError.INVALID_URL, "Invalid WebDAV sync URL format")
    if (parsed.host.isBlank() || parsed.port !in 1..65535) {
        return invalidTarget(SyncTargetValidationError.MISSING_HOST, "URL is missing a valid host or port")
    }
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
        return invalidTarget(
            SyncTargetValidationError.USERINFO_FORBIDDEN,
            "URL must not contain user:password@; use the credential fields instead",
        )
    }
    if (parsed.query != null || parsed.fragment != null) {
        return invalidTarget(
            SyncTargetValidationError.QUERY_OR_FRAGMENT_FORBIDDEN,
            "URL cannot contain query parameters or fragments",
        )
    }

    val isCleartext = !parsed.isHttps
    if (isCleartext && !allowCleartext) {
        return SyncTargetValidation(
            requiresCleartextConfirmation = true,
            errorCode = SyncTargetValidationError.CLEARTEXT_CONFIRMATION_REQUIRED,
            errorMessage = "Cleartext HTTP sync URL requires explicit confirmation",
        )
    }

    return SyncTargetValidation(
        normalizedBaseUrl = trimmed.trimEnd('/'),
        requiresCleartextConfirmation = isCleartext,
    )
}

private fun validateSyncRemoteDirectory(remoteDirectory: String): SyncTargetValidation {
    val rawDir = remoteDirectory.trim()
    if (rawDir.any { it.code < 0x20 || it.code == 0x7F }) {
        return invalidTarget(SyncTargetValidationError.CONTROL_CHAR_FORBIDDEN, "Remote directory contains control characters")
    }
    if ('?' in rawDir || '#' in rawDir) {
        return invalidTarget(
            SyncTargetValidationError.QUERY_OR_FRAGMENT_FORBIDDEN,
            "Remote directory cannot contain query or fragment characters",
        )
    }
    if (containsForbiddenPathToken(rawDir)) {
        return invalidTarget(
            SyncTargetValidationError.INVALID_DIRECTORY,
            "Remote directory contains forbidden path traversal or separator tokens",
        )
    }

    val rawSegments = rawDir.split('/').filter { it.isNotEmpty() }
    val cleanSegments = ArrayList<String>(rawSegments.size)
    for (seg in rawSegments) {
        val trimmedSeg = seg.trim()
        if (trimmedSeg.isEmpty() || trimmedSeg == "." || trimmedSeg == ".." || ".." in trimmedSeg) {
            return invalidTarget(
                SyncTargetValidationError.INVALID_DIRECTORY,
                "Remote directory segment is invalid",
            )
        }
        cleanSegments += trimmedSeg
    }
    if (cleanSegments.size > MAX_SYNC_DIRECTORY_DEPTH) {
        return invalidTarget(
            SyncTargetValidationError.DIRECTORY_DEPTH_EXCEEDED,
            "Remote directory depth cannot exceed $MAX_SYNC_DIRECTORY_DEPTH levels",
        )
    }
    val normalized = if (cleanSegments.isEmpty()) "/" else "/" + cleanSegments.joinToString("/")
    return SyncTargetValidation(
        normalizedDirectory = normalized,
        directorySegments = cleanSegments,
    )
}

private fun validateSyncRemoteFileName(remoteFileName: String): SyncTargetValidation? {
    val fileName = remoteFileName.trim()
    if (fileName.isEmpty() || fileName.length > MAX_SYNC_FILE_NAME_LENGTH) {
        return invalidTarget(SyncTargetValidationError.INVALID_FILE_NAME, "Backup file name is empty or too long")
    }
    if (fileName.startsWith('.') || fileName.contains("..")) {
        return invalidTarget(SyncTargetValidationError.INVALID_FILE_NAME, "Backup file name must not contain path traversal")
    }
    if (!SAFE_SYNC_FILE_NAME_REGEX.matches(fileName)) {
        return invalidTarget(
            SyncTargetValidationError.INVALID_FILE_NAME,
            "Backup file name may only contain letters, digits, '.', '_' and '-'",
        )
    }
    if (!fileName.endsWith(SYNC_BACKUP_FILE_EXTENSION, ignoreCase = true) ||
        fileName.length <= SYNC_BACKUP_FILE_EXTENSION.length
    ) {
        return invalidTarget(
            SyncTargetValidationError.INVALID_FILE_NAME,
            "Backup file name must end with $SYNC_BACKUP_FILE_EXTENSION",
        )
    }
    return null
}

private fun containsControlOrWhitespace(value: String): Boolean =
    value.any { ch -> ch.code <= 0x20 || ch.code == 0x7F }

private fun containsForbiddenPathToken(rawPath: String): Boolean {
    if ('\\' in rawPath) return true
    val lower = rawPath.lowercase(Locale.US)
    if ("%2e" in lower || "%2f" in lower || "%5c" in lower) return true
    val segments = rawPath.split('/')
    return segments.any { seg -> seg == "." || seg == ".." || ".." in seg }
}

private fun invalidTarget(code: SyncTargetValidationError, message: String): SyncTargetValidation =
    SyncTargetValidation(errorCode = code, errorMessage = message)

internal fun normalizeSyncHost(rawHost: String): String {
    val clean = rawHost.trim().removePrefix("[").removeSuffix("]").lowercase(Locale.US)
    if (':' in clean) {
        runCatching { InetAddress.getByName(clean).hostAddress?.lowercase(Locale.US) }
            .getOrNull()
            ?.let { return it }
    }
    return clean
}

/**
 * 独立存储 App 自身 WebDAV 备份同步配置：
 * - 所有键统一前缀 `backup_sync.webdav.*`；
 * - 密码与可选保存口令分别使用独立 Keystore AAD（`backup_sync:webdav:password`、`backup_sync:webdav:passphrase`）加密；
 * - 与 `UvuBackupArchive` 零交集，绝不随 `.uvubak` 导出或覆盖。
 */
class WebDavSyncConfigRepository(
    private val storage: Storage,
    private val credentialCipher: CredentialCipher,
    private val onOriginChanged: (String) -> Unit = AppHttpTlsRuntime::evictOriginByUrl,
) {
    suspend fun load(): WebDavSyncConfig {
        val snapshot = storage.readSnapshot()
        val baseUrl = snapshot?.getString(KEY_BASE_URL, "").orEmpty()
            .ifEmpty { storage.getString(KEY_BASE_URL, "").orEmpty() }
        val remoteDir = snapshot?.getString(KEY_REMOTE_DIR, DEFAULT_SYNC_REMOTE_DIRECTORY)
            ?: storage.getString(KEY_REMOTE_DIR, DEFAULT_SYNC_REMOTE_DIRECTORY)
            ?: DEFAULT_SYNC_REMOTE_DIRECTORY
        val remoteFile = snapshot?.getString(KEY_REMOTE_FILE, DEFAULT_SYNC_REMOTE_FILE_NAME)
            ?: storage.getString(KEY_REMOTE_FILE, DEFAULT_SYNC_REMOTE_FILE_NAME)
            ?: DEFAULT_SYNC_REMOTE_FILE_NAME
        val username = snapshot?.getString(KEY_USERNAME, "")
            ?: storage.getString(KEY_USERNAME, "").orEmpty()
        val passwordEnc = snapshot?.getString(KEY_PASSWORD_ENC, "")
            ?: storage.getString(KEY_PASSWORD_ENC, "").orEmpty()
        val rememberPassphrase = snapshot?.getBoolean(KEY_REMEMBER_PASSPHRASE, false)
            ?: storage.getBoolean(KEY_REMEMBER_PASSPHRASE, false)
        val passphraseEnc = snapshot?.getString(KEY_PASSPHRASE_ENC, "")
            ?: storage.getString(KEY_PASSPHRASE_ENC, "").orEmpty()
        val allowInsecureTls = snapshot?.getBoolean(KEY_ALLOW_INSECURE_TLS, false)
            ?: storage.getBoolean(KEY_ALLOW_INSECURE_TLS, false)
        val includeSecrets = snapshot?.getBoolean(KEY_INCLUDE_SECRETS, true)
            ?: storage.getBoolean(KEY_INCLUDE_SECRETS, true)
        val lastPushAtMs = (snapshot?.getString(KEY_LAST_PUSH_AT_MS, "0")
            ?: storage.getString(KEY_LAST_PUSH_AT_MS, "0")).orEmpty().toLongOrNull() ?: 0L
        val lastPullAtMs = (snapshot?.getString(KEY_LAST_PULL_AT_MS, "0")
            ?: storage.getString(KEY_LAST_PULL_AT_MS, "0")).orEmpty().toLongOrNull() ?: 0L
        val lastRemoteEtag = snapshot?.getString(KEY_LAST_REMOTE_ETAG, "")
            ?: storage.getString(KEY_LAST_REMOTE_ETAG, "").orEmpty()

        var unavailable = false
        val password = decryptSecretOrMarkUnavailable(
            purpose = AAD_WEBDAV_SYNC_PASSWORD,
            protectedValue = passwordEnc,
            onUnavailable = { unavailable = true },
        )
        val savedPassphrase = if (rememberPassphrase) {
            decryptSecretOrMarkUnavailable(
                purpose = AAD_WEBDAV_SYNC_PASSPHRASE,
                protectedValue = passphraseEnc,
                onUnavailable = { unavailable = true },
            )
        } else {
            ""
        }

        val cleanUrl = baseUrl.trim().trimEnd('/')
        return WebDavSyncConfig(
            baseUrl = cleanUrl,
            remoteDirectory = remoteDir.ifBlank { DEFAULT_SYNC_REMOTE_DIRECTORY },
            remoteFileName = remoteFile.ifBlank { DEFAULT_SYNC_REMOTE_FILE_NAME },
            username = username.trim(),
            password = password,
            rememberBackupPassphrase = rememberPassphrase,
            savedBackupPassphrase = savedPassphrase,
            allowInsecureTls = allowInsecureTls && cleanUrl.startsWith("https://", ignoreCase = true),
            includeSecrets = includeSecrets,
            lastPushAtMs = lastPushAtMs.coerceAtLeast(0L),
            lastPullAtMs = lastPullAtMs.coerceAtLeast(0L),
            lastRemoteEtag = lastRemoteEtag,
            credentialUnavailable = unavailable,
            allowCleartext = cleanUrl.startsWith("http://", ignoreCase = true),
        )
    }

    suspend fun save(
        config: WebDavSyncConfig,
        allowCleartext: Boolean = false,
    ): WebDavSyncConfig {
        val validation = validateAndNormalizeSyncTarget(
            baseUrl = config.baseUrl,
            remoteDirectory = config.remoteDirectory,
            remoteFileName = config.remoteFileName,
            allowCleartext = allowCleartext,
        )
        require(validation.isValid) { validation.errorMessage ?: "Invalid WebDAV sync target" }
        if (config.rememberBackupPassphrase) {
            val minLen = minBackupPassphraseLength(config.includeSecrets)
            require(config.savedBackupPassphrase.length >= minLen) {
                "Saved backup passphrase must be at least $minLen characters"
            }
        }

        val normalizedUrl = requireNotNull(validation.normalizedBaseUrl)
        val normalizedDir = requireNotNull(validation.normalizedDirectory)
        val normalizedFile = requireNotNull(validation.normalizedFileName)
        val effectiveInsecureTls = config.allowInsecureTls && normalizedUrl.startsWith("https://", ignoreCase = true)

        val previousUrl = runSuspendCatching { storage.getString(KEY_BASE_URL, "").orEmpty() }.getOrDefault("")
        val previousDir = runSuspendCatching { storage.getString(KEY_REMOTE_DIR, "").orEmpty() }.getOrDefault("")
        val previousFile = runSuspendCatching { storage.getString(KEY_REMOTE_FILE, "").orEmpty() }.getOrDefault("")
        val targetChanged = previousUrl != normalizedUrl || previousDir != normalizedDir || previousFile != normalizedFile

        val protectedPassword = if (config.password.isNotEmpty()) {
            withContext(Dispatchers.Default) {
                credentialCipher.protect(AAD_WEBDAV_SYNC_PASSWORD, config.password)
            }
        } else {
            ""
        }
        val effectiveRemember = config.rememberBackupPassphrase
        val protectedPassphrase = if (effectiveRemember) {
            withContext(Dispatchers.Default) {
                credentialCipher.protect(AAD_WEBDAV_SYNC_PASSPHRASE, config.savedBackupPassphrase)
            }
        } else {
            ""
        }

        val effectiveEtag = if (targetChanged) "" else config.lastRemoteEtag
        storage.edit {
            putString(KEY_BASE_URL, normalizedUrl)
            putString(KEY_REMOTE_DIR, normalizedDir)
            putString(KEY_REMOTE_FILE, normalizedFile)
            putString(KEY_USERNAME, config.username.trim())
            if (protectedPassword.isNotEmpty()) {
                putString(KEY_PASSWORD_ENC, protectedPassword)
            } else {
                remove(KEY_PASSWORD_ENC)
            }
            putBoolean(KEY_REMEMBER_PASSPHRASE, effectiveRemember)
            if (protectedPassphrase.isNotEmpty()) {
                putString(KEY_PASSPHRASE_ENC, protectedPassphrase)
            } else {
                remove(KEY_PASSPHRASE_ENC)
            }
            putBoolean(KEY_ALLOW_INSECURE_TLS, effectiveInsecureTls)
            putBoolean(KEY_INCLUDE_SECRETS, config.includeSecrets)
            putString(KEY_LAST_PUSH_AT_MS, config.lastPushAtMs.coerceAtLeast(0L).toString())
            putString(KEY_LAST_PULL_AT_MS, config.lastPullAtMs.coerceAtLeast(0L).toString())
            putString(KEY_LAST_REMOTE_ETAG, effectiveEtag)
        }

        if (previousUrl.isNotBlank()) onOriginChanged(previousUrl)
        onOriginChanged(normalizedUrl)

        return config.copy(
            baseUrl = normalizedUrl,
            remoteDirectory = normalizedDir,
            remoteFileName = normalizedFile,
            username = config.username.trim(),
            rememberBackupPassphrase = effectiveRemember,
            savedBackupPassphrase = if (effectiveRemember) config.savedBackupPassphrase else "",
            allowInsecureTls = effectiveInsecureTls,
            lastRemoteEtag = effectiveEtag,
            credentialUnavailable = false,
            allowCleartext = normalizedUrl.startsWith("http://", ignoreCase = true),
        )
    }

    suspend fun updateSyncMetadata(
        lastPushAtMs: Long? = null,
        lastPullAtMs: Long? = null,
        lastRemoteEtag: String? = null,
    ) {
        storage.edit {
            if (lastPushAtMs != null) putString(KEY_LAST_PUSH_AT_MS, lastPushAtMs.coerceAtLeast(0L).toString())
            if (lastPullAtMs != null) putString(KEY_LAST_PULL_AT_MS, lastPullAtMs.coerceAtLeast(0L).toString())
            if (lastRemoteEtag != null) putString(KEY_LAST_REMOTE_ETAG, lastRemoteEtag)
        }
    }

    suspend fun clear() {
        val previousUrl = runSuspendCatching { storage.getString(KEY_BASE_URL, "").orEmpty() }.getOrDefault("")
        storage.edit {
            ALL_STORAGE_KEYS.forEach(::remove)
        }
        if (previousUrl.isNotBlank()) onOriginChanged(previousUrl)
    }

    private suspend fun decryptSecretOrMarkUnavailable(
        purpose: String,
        protectedValue: String,
        onUnavailable: () -> Unit,
    ): String {
        if (protectedValue.isEmpty()) return ""
        return try {
            withContext(Dispatchers.Default) {
                credentialCipher.unprotect(purpose, protectedValue)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            onUnavailable()
            ""
        }
    }

    companion object {
        const val KEY_PREFIX: String = "backup_sync.webdav."
        const val KEY_BASE_URL: String = "${KEY_PREFIX}base_url"
        const val KEY_REMOTE_DIR: String = "${KEY_PREFIX}remote_dir"
        const val KEY_REMOTE_FILE: String = "${KEY_PREFIX}remote_file"
        const val KEY_USERNAME: String = "${KEY_PREFIX}username"
        const val KEY_PASSWORD_ENC: String = "${KEY_PREFIX}password_enc"
        const val KEY_REMEMBER_PASSPHRASE: String = "${KEY_PREFIX}remember_passphrase"
        const val KEY_PASSPHRASE_ENC: String = "${KEY_PREFIX}passphrase_enc"
        const val KEY_ALLOW_INSECURE_TLS: String = "${KEY_PREFIX}allow_insecure_tls"
        const val KEY_INCLUDE_SECRETS: String = "${KEY_PREFIX}include_secrets"
        const val KEY_LAST_PUSH_AT_MS: String = "${KEY_PREFIX}last_push_at_ms"
        const val KEY_LAST_PULL_AT_MS: String = "${KEY_PREFIX}last_pull_at_ms"
        const val KEY_LAST_REMOTE_ETAG: String = "${KEY_PREFIX}last_remote_etag"

        private val ALL_STORAGE_KEYS = listOf(
            KEY_BASE_URL,
            KEY_REMOTE_DIR,
            KEY_REMOTE_FILE,
            KEY_USERNAME,
            KEY_PASSWORD_ENC,
            KEY_REMEMBER_PASSPHRASE,
            KEY_PASSPHRASE_ENC,
            KEY_ALLOW_INSECURE_TLS,
            KEY_INCLUDE_SECRETS,
            KEY_LAST_PUSH_AT_MS,
            KEY_LAST_PULL_AT_MS,
            KEY_LAST_REMOTE_ETAG,
        )
    }
}

object WebDavSyncConfigRepositoryProvider {
    @Volatile
    private var instance: WebDavSyncConfigRepository? = null

    fun get(context: Context): WebDavSyncConfigRepository {
        val existing = instance
        if (existing != null) return existing
        return synchronized(this) {
            instance ?: WebDavSyncConfigRepository(
                storage = SettingsRepositoryProvider.storage(context.applicationContext),
                credentialCipher = AndroidCredentialCipher(),
                onOriginChanged = AppHttpTlsRuntime::evictOriginByUrl,
            ).also { instance = it }
        }
    }
}
