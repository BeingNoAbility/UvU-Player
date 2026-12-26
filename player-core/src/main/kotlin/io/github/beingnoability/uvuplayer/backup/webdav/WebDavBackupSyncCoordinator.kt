package io.github.beingnoability.uvuplayer.backup.webdav

import android.content.Context
import io.github.beingnoability.uvuplayer.backup.BackupImportSummary
import io.github.beingnoability.uvuplayer.backup.CorruptedBackupArchiveException
import io.github.beingnoability.uvuplayer.backup.InvalidBackupPassphraseException
import io.github.beingnoability.uvuplayer.backup.UvuBackupCodec
import io.github.beingnoability.uvuplayer.backup.UvuBackupManager
import io.github.beingnoability.uvuplayer.backup.minBackupPassphraseLength
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.network.AppHttpTlsRuntime
import io.github.beingnoability.uvuplayer.core.security.redactSensitiveText
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val LOCAL_INCOGNITO_REENCRYPT_ITERATIONS = 10_000

/**
 * 拉取远端加密快照并完成本地 AES-256-GCM 验签/解密后的预览摘要（尚未写入任何本地仓库）。
 */
data class RemoteSyncPreview(
    val archiveBytes: ByteArray,
    val remoteEtag: String,
    val remoteLastModifiedMs: Long?,
    val exportedAtMs: Long,
    val includeSecrets: Boolean,
    val webDavCount: Int,
    val smbCount: Int,
    val pinnedFolderCount: Int,
    val historyCount: Int,
    val folderPlaybackPrefsCount: Int,
    val extensionCount: Int,
    val incognitoActive: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RemoteSyncPreview) return false
        return archiveBytes.contentEquals(other.archiveBytes) &&
            remoteEtag == other.remoteEtag &&
            remoteLastModifiedMs == other.remoteLastModifiedMs &&
            exportedAtMs == other.exportedAtMs &&
            includeSecrets == other.includeSecrets &&
            webDavCount == other.webDavCount &&
            smbCount == other.smbCount &&
            pinnedFolderCount == other.pinnedFolderCount &&
            historyCount == other.historyCount &&
            folderPlaybackPrefsCount == other.folderPlaybackPrefsCount &&
            extensionCount == other.extensionCount &&
            incognitoActive == other.incognitoActive
    }

    override fun hashCode(): Int {
        var result = archiveBytes.contentHashCode()
        result = 31 * result + remoteEtag.hashCode()
        result = 31 * result + (remoteLastModifiedMs?.hashCode() ?: 0)
        result = 31 * result + exportedAtMs.hashCode()
        result = 31 * result + includeSecrets.hashCode()
        result = 31 * result + webDavCount
        result = 31 * result + smbCount
        result = 31 * result + pinnedFolderCount
        result = 31 * result + historyCount
        result = 31 * result + folderPlaybackPrefsCount
        result = 31 * result + extensionCount
        result = 31 * result + incognitoActive.hashCode()
        return result
    }
}

sealed interface SyncPushOutcome {
    data class Success(
        val bytesUploaded: Int,
        val pushedAtMs: Long,
        val remoteEtag: String,
        val incognitoSkippedHistory: Boolean,
    ) : SyncPushOutcome

    data class Conflict(
        val remote: RemoteSyncMetadata,
    ) : SyncPushOutcome

    data class PassphraseTooShort(
        val minLength: Int,
    ) : SyncPushOutcome

    data object NotConfigured : SyncPushOutcome
    data object CredentialsUnavailable : SyncPushOutcome

    data class Error(
        val kind: SyncErrorKind,
        val message: String,
        val httpStatus: Int? = null,
    ) : SyncPushOutcome
}

sealed interface SyncPullPreviewOutcome {
    data class Ready(val preview: RemoteSyncPreview) : SyncPullPreviewOutcome
    data object NotConfigured : SyncPullPreviewOutcome
    data object CredentialsUnavailable : SyncPullPreviewOutcome
    data object EmptyPassphrase : SyncPullPreviewOutcome
    data object WrongPassphrase : SyncPullPreviewOutcome
    data object CorruptedArchive : SyncPullPreviewOutcome
    data class Error(
        val kind: SyncErrorKind,
        val message: String,
        val httpStatus: Int? = null,
    ) : SyncPullPreviewOutcome
}

sealed interface SyncPullApplyOutcome {
    data class Success(
        val summary: BackupImportSummary,
        val incognitoSkippedHistory: Boolean,
    ) : SyncPullApplyOutcome

    data object Cancelled : SyncPullApplyOutcome
    data object WrongPassphrase : SyncPullApplyOutcome
    data object CorruptedArchive : SyncPullApplyOutcome
    data class Error(val message: String) : SyncPullApplyOutcome
}

/**
 * 纯字符串重叠检测（零媒体源类型导入）：
 * 判断备份同步目标 `(syncBaseUrl + syncRemoteDirectory)` 是否与任意只读媒体源 URL 处于同源且路径前缀重叠。
 */
fun detectReadOnlySourceOverlap(
    syncBaseUrl: String,
    syncRemoteDirectory: String,
    readOnlyMediaBaseUrls: List<String>,
): Boolean {
    if (readOnlyMediaBaseUrls.isEmpty()) return false
    val syncUrl = syncBaseUrl.trim().toHttpUrlOrNull() ?: return false
    val syncScheme = syncUrl.scheme
    val syncHost = normalizeSyncHost(syncUrl.host)
    val syncPort = syncUrl.port
    val syncDirSegs = syncRemoteDirectory.trim().split('/').filter { it.isNotEmpty() }
    val syncFullPath = syncUrl.pathSegments.filter { it.isNotEmpty() } + syncDirSegs

    for (rawMediaUrl in readOnlyMediaBaseUrls) {
        val mediaUrl = rawMediaUrl.trim().toHttpUrlOrNull() ?: continue
        if (!syncScheme.equals(mediaUrl.scheme, ignoreCase = true)) continue
        if (syncHost != normalizeSyncHost(mediaUrl.host)) continue
        if (syncPort != mediaUrl.port) continue

        val mediaPath = mediaUrl.pathSegments.filter { it.isNotEmpty() }
        if (pathSegmentsOverlap(syncFullPath, mediaPath)) {
            return true
        }
    }
    return false
}

private fun pathSegmentsOverlap(pathA: List<String>, pathB: List<String>): Boolean {
    val minLen = minOf(pathA.size, pathB.size)
    for (i in 0 until minLen) {
        if (pathA[i] != pathB[i]) return false
    }
    return true
}

/**
 * 显式手动 WebDAV 加密备份同步编排器：
 * - 无后台定时轮询、无静默覆盖；
 * - 两段式拉取：`previewRemoteSnapshot()` 先下载并验签解密摘要 -> 用户确认 -> `applyPulledArchive()` 写入本地仓库；
 * - 无痕模式（`recordPlaybackHistory == false`）下严格跳过播放历史与 `FolderPlaybackPrefs` 的推拉。
 */
class WebDavBackupSyncCoordinator(
    private val configRepository: WebDavSyncConfigRepository,
    private val exportArchive: suspend (passphrase: String, includeSecrets: Boolean) -> ByteArray,
    private val importArchive: suspend (archiveBytes: ByteArray, passphrase: String, restoreSecrets: Boolean) -> BackupImportSummary,
    private val isRecordPlaybackHistoryEnabled: suspend () -> Boolean,
    private val clientFactory: (config: WebDavSyncConfig, onCloseEvict: ((String) -> Unit)?) -> WebDavBackupSyncClient =
        { cfg, evict -> WebDavBackupSyncClient(config = cfg, allowCleartext = true, onCloseEvictOrigin = evict) },
    private val evictTemporaryOrigin: (String) -> Unit = AppHttpTlsRuntime::evictOriginByUrl,
) {

    suspend fun loadConfig(): WebDavSyncConfig = configRepository.load()

    suspend fun saveConfig(
        config: WebDavSyncConfig,
        allowCleartext: Boolean = false,
    ): WebDavSyncConfig = configRepository.save(config, allowCleartext = allowCleartext)

    suspend fun clearConfig() {
        configRepository.clear()
    }

    /** 测试目标连通性（草稿临时自签原点在 `finally` 中自动驱逐，避免污染运行时连接池）。 */
    suspend fun testTarget(
        draftConfig: WebDavSyncConfig,
        allowCleartext: Boolean = false,
    ): SyncConnectionTestResult {
        val validation = validateAndNormalizeSyncTarget(
            baseUrl = draftConfig.baseUrl,
            remoteDirectory = draftConfig.remoteDirectory,
            remoteFileName = draftConfig.remoteFileName,
            allowCleartext = allowCleartext,
        )
        if (!validation.isValid) {
            return SyncConnectionTestResult.NetworkError(validation.errorMessage ?: "Invalid sync target")
        }
        val normalizedDraftUrl = requireNotNull(validation.normalizedBaseUrl)
        val saved = runSuspendCatching { configRepository.load() }.getOrNull()
        val savedAllowsInsecure = saved != null &&
            saved.allowInsecureTls &&
            saved.baseUrl.isNotBlank() &&
            syncUrlsHaveSameOrigin(saved.baseUrl, normalizedDraftUrl)
        val shouldEvictDraftOrigin = draftConfig.allowInsecureTls &&
            normalizedDraftUrl.startsWith("https://", ignoreCase = true) &&
            !savedAllowsInsecure
        val evictHook: ((String) -> Unit)? = if (shouldEvictDraftOrigin) evictTemporaryOrigin else null

        return clientFactory(
            draftConfig.copy(
                baseUrl = normalizedDraftUrl,
                remoteDirectory = requireNotNull(validation.normalizedDirectory),
                remoteFileName = requireNotNull(validation.normalizedFileName),
            ),
            evictHook,
        ).use { client ->
            client.testTarget()
        }
    }

    /** 显式手动推送加密快照（支持 ETag 冲突检测与用户确认后的显式覆盖）。 */
    suspend fun pushSnapshot(
        passphrase: String,
        allowOverwrite: Boolean = false,
    ): SyncPushOutcome {
        val config = configRepository.load()
        if (!config.isConfigured) return SyncPushOutcome.NotConfigured
        if (config.credentialUnavailable) return SyncPushOutcome.CredentialsUnavailable

        val minLen = minBackupPassphraseLength(config.includeSecrets)
        if (passphrase.length < minLen) return SyncPushOutcome.PassphraseTooShort(minLen)

        val historyEnabled = isRecordPlaybackHistoryEnabled()
        val archiveBytes = try {
            exportArchive(passphrase, config.includeSecrets)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            return SyncPushOutcome.Error(
                SyncErrorKind.INVALID_PAYLOAD,
                redactSensitiveText(error.message ?: "Failed to build backup archive"),
            )
        }

        val pushResult = clientFactory(config, null).use { client ->
            client.pushSnapshot(
                archiveBytes = archiveBytes,
                expectedEtag = config.lastRemoteEtag.ifBlank { null },
                allowOverwrite = allowOverwrite,
            )
        }
        return when (pushResult) {
            is SyncPushResult.Success -> {
                configRepository.updateSyncMetadata(
                    lastPushAtMs = pushResult.pushedAtMs,
                    lastRemoteEtag = pushResult.remoteEtag,
                )
                SyncPushOutcome.Success(
                    bytesUploaded = pushResult.bytesUploaded,
                    pushedAtMs = pushResult.pushedAtMs,
                    remoteEtag = pushResult.remoteEtag,
                    incognitoSkippedHistory = !historyEnabled,
                )
            }
            is SyncPushResult.Conflict -> SyncPushOutcome.Conflict(pushResult.remote)
            is SyncPushResult.Error -> SyncPushOutcome.Error(
                kind = pushResult.kind,
                message = pushResult.message,
                httpStatus = pushResult.httpStatus,
            )
        }
    }

    /**
     * 两段式拉取第 1 步：受控下载并在内存中完成 AES-256-GCM 验签与解密，产出摘要预览（不修改任何本地仓库）。
     */
    suspend fun previewRemoteSnapshot(passphrase: String): SyncPullPreviewOutcome {
        val config = configRepository.load()
        if (!config.isConfigured) return SyncPullPreviewOutcome.NotConfigured
        if (config.credentialUnavailable) return SyncPullPreviewOutcome.CredentialsUnavailable
        if (passphrase.isEmpty()) return SyncPullPreviewOutcome.EmptyPassphrase

        val pulled = try {
            clientFactory(config, null).use { client -> client.pullSnapshot() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (syncError: WebDavSyncException) {
            return SyncPullPreviewOutcome.Error(
                kind = syncError.kind,
                message = redactSensitiveText(syncError.message),
                httpStatus = syncError.httpStatus,
            )
        } catch (error: Throwable) {
            return SyncPullPreviewOutcome.Error(
                kind = SyncErrorKind.NETWORK_ERROR,
                message = redactSensitiveText(error.message ?: "Failed to pull backup snapshot"),
            )
        }

        val chars = passphrase.toCharArray()
        val decoded = try {
            withContext(Dispatchers.Default) {
                UvuBackupCodec.decrypt(pulled.archiveBytes, chars)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: InvalidBackupPassphraseException) {
            return SyncPullPreviewOutcome.WrongPassphrase
        } catch (_: CorruptedBackupArchiveException) {
            return SyncPullPreviewOutcome.CorruptedArchive
        } finally {
            chars.fill('\u0000')
        }

        val localHistoryEnabled = isRecordPlaybackHistoryEnabled()
        val incognitoActive = !localHistoryEnabled || !decoded.settings.recordPlaybackHistory
        val preview = RemoteSyncPreview(
            archiveBytes = pulled.archiveBytes,
            remoteEtag = pulled.etag,
            remoteLastModifiedMs = pulled.lastModifiedMs,
            exportedAtMs = decoded.exportedAtMs,
            includeSecrets = decoded.includeSecrets,
            webDavCount = decoded.webDavConnections.size,
            smbCount = decoded.smbConnections.size,
            pinnedFolderCount = decoded.pinnedFolders.size,
            historyCount = if (incognitoActive) 0 else decoded.playbackHistory.size,
            folderPlaybackPrefsCount = if (incognitoActive) 0 else decoded.folderPlaybackPrefs.size,
            extensionCount = decoded.extensions.size,
            incognitoActive = incognitoActive,
        )
        return SyncPullPreviewOutcome.Ready(preview)
    }

    /**
     * 两段式拉取第 2 步：在用户确认摘要后，将已验证的加密快照交由 `UvuBackupManager.importArchive` 合并写入本地。
     * 若当前处于无痕模式，先在内存中剔除历史与目录播放偏好并保持 `recordPlaybackHistory = false`，严守无痕红线。
     */
    suspend fun applyPulledArchive(
        preview: RemoteSyncPreview,
        passphrase: String,
        restoreSecrets: Boolean,
    ): SyncPullApplyOutcome {
        val localHistoryEnabled = isRecordPlaybackHistoryEnabled()
        return try {
            val effectiveArchiveBytes = if (!localHistoryEnabled) {
                stripHistoryForIncognitoPull(preview.archiveBytes, passphrase)
            } else {
                preview.archiveBytes
            }
            val summary = importArchive(effectiveArchiveBytes, passphrase, restoreSecrets)
            configRepository.updateSyncMetadata(
                lastPullAtMs = System.currentTimeMillis(),
                lastRemoteEtag = preview.remoteEtag.ifBlank { null },
            )
            SyncPullApplyOutcome.Success(
                summary = summary,
                incognitoSkippedHistory = !localHistoryEnabled || preview.incognitoActive,
            )
        } catch (_: InvalidBackupPassphraseException) {
            SyncPullApplyOutcome.WrongPassphrase
        } catch (_: CorruptedBackupArchiveException) {
            SyncPullApplyOutcome.CorruptedArchive
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            SyncPullApplyOutcome.Error(redactSensitiveText(error.message ?: "Failed to apply backup archive"))
        }
    }

    /** 组合两段式拉取流程：预览 -> 调用方确认 -> 合并写入。 */
    suspend fun inspectRemoteAndPull(
        passphrase: String,
        restoreSecrets: Boolean,
        onConfirmPreview: suspend (RemoteSyncPreview) -> Boolean,
    ): Pair<SyncPullPreviewOutcome, SyncPullApplyOutcome?> {
        val previewOutcome = previewRemoteSnapshot(passphrase)
        if (previewOutcome !is SyncPullPreviewOutcome.Ready) {
            return previewOutcome to null
        }
        val approved = onConfirmPreview(previewOutcome.preview)
        if (!approved) {
            return previewOutcome to SyncPullApplyOutcome.Cancelled
        }
        val applyOutcome = applyPulledArchive(previewOutcome.preview, passphrase, restoreSecrets)
        return previewOutcome to applyOutcome
    }

    private suspend fun stripHistoryForIncognitoPull(
        archiveBytes: ByteArray,
        passphrase: String,
    ): ByteArray = withContext(Dispatchers.Default) {
        val chars = passphrase.toCharArray()
        try {
            val decoded = UvuBackupCodec.decrypt(archiveBytes, chars)
            val sanitized = decoded.copy(
                settings = decoded.settings.copy(recordPlaybackHistory = false),
                playbackHistory = emptyList(),
                folderPlaybackPrefs = emptyList(),
                extensions = decoded.extensions.mapValues { (_, data) ->
                    data.copy(opaquePayloadJson = null)
                },
            )
            UvuBackupCodec.encrypt(
                payload = sanitized,
                passphrase = chars,
                iterations = LOCAL_INCOGNITO_REENCRYPT_ITERATIONS,
            )
        } finally {
            chars.fill('\u0000')
        }
    }

    companion object {
        fun forContext(context: Context): WebDavBackupSyncCoordinator {
            val app = context.applicationContext
            val backupManager = UvuBackupManager.forContext(app)
            val settingsRepo = SettingsRepositoryProvider.get(app)
            return WebDavBackupSyncCoordinator(
                configRepository = WebDavSyncConfigRepositoryProvider.get(app),
                exportArchive = { passphrase, includeSecrets ->
                    backupManager.exportArchive(passphrase, includeSecrets)
                },
                importArchive = { archiveBytes, passphrase, restoreSecrets ->
                    backupManager.importArchive(archiveBytes, passphrase, restoreSecrets)
                },
                isRecordPlaybackHistoryEnabled = {
                    settingsRepo.awaitLoaded()
                    settingsRepo.state.value.appearance.recordPlaybackHistory
                },
            )
        }
    }
}
