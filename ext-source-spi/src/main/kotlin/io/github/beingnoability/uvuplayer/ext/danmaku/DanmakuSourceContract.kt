package io.github.beingnoability.uvuplayer.ext.danmaku

import io.github.beingnoability.uvuplayer.ext.identity.MatchConfidence
import io.github.beingnoability.uvuplayer.ext.identity.MediaFormHint
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentityParser
import io.github.beingnoability.uvuplayer.ext.identity.MediaIdentitySignals
import io.github.beingnoability.uvuplayer.ext.runtime.MediaFingerprintResult
import io.github.beingnoability.uvuplayer.ext.runtime.MediaWindowStreamer
import io.github.beingnoability.uvuplayer.ext.runtime.SidecarFile
import io.github.beingnoability.uvuplayer.ext.runtime.SourceRuntimeContext
import io.github.beingnoability.uvuplayer.ext.settings.LocalizedText
import io.github.beingnoability.uvuplayer.ext.settings.SourceConnectionTestResult
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingsSchema
import io.github.beingnoability.uvuplayer.ext.settings.SourceSettingsValidationError
import kotlinx.serialization.Serializable

public enum class MatchOriginKind {
    EXTERNAL_ATTACHED,
    LOCAL_SIDECAR,
    LOCAL_IMPORT,
    MANUAL,
    FOLDER_CACHE,
    EXTERNAL_ID,
    FINGERPRINT,
    METADATA_SEARCH,
    HINT_RESCUE,
    NONE,
}

public data class DanmakuMatchOrigin(
    val kind: MatchOriginKind,
    val detailLabel: String? = null,
)

public enum class DanmakuManualMatchMode {
    NONE,
    TWO_STEP_SERIES_EPISODE,
    SINGLE_STEP_ITEM_SEARCH,
    DIRECT_ID_OR_URL,
    LOCAL_FILE_PICKER,
}

public data class DanmakuSourceCapabilities(
    val usesFingerprint: Boolean = false,
    val sidecarSuffixes: List<String> = emptyList(),
    val externalIdNamespaces: Set<String> = emptySet(),
    val manualMatchMode: DanmakuManualMatchMode = DanmakuManualMatchMode.NONE,
    val directIdPlaceholder: LocalizedText? = null,
    val supportsFolderPropagation: Boolean = false,
    val supportsOfficialShift: Boolean = false,
    val localImportMimeTypes: List<String> = emptyList(),
)

public sealed interface DanmakuSourceError {
    public data class RateLimited(val retryAfterSec: Long?) : DanmakuSourceError
    public data class AuthFailed(val detail: String) : DanmakuSourceError
    public data class Network(val detail: String) : DanmakuSourceError
}

public data class DanmakuSeriesCandidate(
    val seriesId: String,
    val title: String,
    val typeLabel: String? = null,
)

public data class DanmakuItemCandidate(
    val itemId: String,
    val seriesId: String? = null,
    val seriesTitle: String = "",
    val title: String,
    val episodeNumber: String? = null,
)

/**
 * 同目录弹幕绑定（按 `(sourceId, folderCacheKey)` 隔离，严格执行反投毒门控）。
 */
@Serializable
public data class DanmakuFolderBinding(
    val sourceId: String,
    val seriesId: String,
    val seriesTitle: String,
    val episodeOffset: Int = 0,
    val mediaForm: String = MediaFormHint.UNKNOWN.name,
    val sampleFileTitle: String = "",
    val updatedAtMs: Long,
    val manual: Boolean = false,
    val expiresAt: Long? = null,
)

public fun canWriteFolderDanmakuBinding(
    folderCacheKey: String?,
    signals: MediaIdentitySignals?,
    pickedNumericEpisode: Int?,
    localNumericEpisode: Int?,
): Boolean {
    if (folderCacheKey.isNullOrBlank() || signals == null) return false
    if (signals.isHeterogeneousFolder || signals.isGenericFolder) return false
    if (signals.isSpecial) return false
    if (signals.mediaFormHint == MediaFormHint.MOVIE ||
        signals.mediaFormHint == MediaFormHint.OVA ||
        signals.mediaFormHint == MediaFormHint.SP
    ) {
        return false
    }
    return pickedNumericEpisode != null && pickedNumericEpisode > 0 &&
        localNumericEpisode != null && localNumericEpisode > 0
}

public fun shouldUseFolderDanmakuBinding(
    binding: DanmakuFolderBinding,
    signals: MediaIdentitySignals?,
): Boolean {
    if (signals == null || signals.isGenericFolder || signals.isHeterogeneousFolder) return false
    if (signals.isSpecial) return false
    val cachedForm = runCatching { MediaFormHint.valueOf(binding.mediaForm) }.getOrDefault(MediaFormHint.UNKNOWN)
    val curForm = signals.mediaFormHint
    if (curForm in setOf(MediaFormHint.MOVIE, MediaFormHint.OVA, MediaFormHint.SP)) return false
    if (cachedForm in setOf(MediaFormHint.MOVIE, MediaFormHint.OVA, MediaFormHint.SP) && curForm == MediaFormHint.TV) {
        return false
    }
    val fileTitle = MediaIdentityParser.parse(signals.fileName).seriesRoot
    if (fileTitle.isNotBlank()) {
        val overlapCached = hasDanmakuTitleOverlap(fileTitle, binding.seriesTitle)
        val overlapRoot = hasDanmakuTitleOverlap(fileTitle, signals.seriesRoot)
        val overlapSample = binding.sampleFileTitle.isNotBlank() && hasDanmakuTitleOverlap(fileTitle, binding.sampleFileTitle)
        if (!overlapCached && !overlapRoot && !overlapSample) {
            val fileIsPureLatin = isPureLatinDanmakuTitle(fileTitle)
            val sameScriptConflict = if (fileIsPureLatin) {
                (binding.sampleFileTitle.isNotBlank() && isPureLatinDanmakuTitle(binding.sampleFileTitle)) ||
                    (binding.seriesTitle.isNotBlank() && isPureLatinDanmakuTitle(binding.seriesTitle)) ||
                    (signals.seriesRoot.isNotBlank() && isPureLatinDanmakuTitle(signals.seriesRoot))
            } else {
                true
            }
            if (sameScriptConflict) return false
        }
    }
    return true
}

private fun isPureLatinDanmakuTitle(raw: String): Boolean {
    val norm = MediaIdentityParser.normalizeForMatch(raw)
    return norm.isNotEmpty() && norm.all { it in 'a'..'z' || it in '0'..'9' }
}

private fun hasDanmakuTitleOverlap(a: String, b: String): Boolean {
    val na = MediaIdentityParser.normalizeForMatch(a)
    val nb = MediaIdentityParser.normalizeForMatch(b)
    if (na.isEmpty() || nb.isEmpty()) return false
    if (na == nb || na.contains(nb) || nb.contains(na)) return true
    val setA = na.toSet()
    val setB = nb.toSet()
    val common = setA.count { it in setB }
    return common.toDouble() / minOf(setA.size, setB.size).toDouble() >= 0.34
}

/** 外部调用方随播放会话附带的弹幕资源描述（纯 JVM 契约，零 `:player-core-spi` 依赖）。 */
public data class ExternalDanmakuAttachment(
    val displayName: String,
    val formatHint: String = "",
    val remoteUrl: String? = null,
    val openBytes: (suspend (maxBytes: Long) -> ByteArray?)? = null,
) {
    override fun toString(): String =
        "ExternalDanmakuAttachment(displayName=$displayName, formatHint=$formatHint, " +
            "hasRemoteUrl=${!remoteUrl.isNullOrBlank()}, hasOpenBytes=${openBytes != null})"
}

/** 单集会话期弹幕匹配上下文（持有会话级流式读取、单飞指纹缓存、旁挂读取与外部附带弹幕能力）。 */
public data class DanmakuMatchContext(
    val mediaKey: String,
    val fileName: String,
    val logicalPath: String = "",
    val signals: MediaIdentitySignals,
    val fileSizeBytes: Long? = null,
    val seasonHint: Int? = null,
    val episodeHint: Int? = null,
    val episodeOrdinalHint: Int? = null,
    val episodeOffsetHint: Long = 0L,
    val seriesTitleHint: String? = null,
    val externalIds: Map<String, String> = emptyMap(),
    val externalHints: Map<String, String> = emptyMap(),
    val streamMediaWindow: MediaWindowStreamer = MediaWindowStreamer { _, _, _ -> null },
    val getOrComputeFingerprint: suspend (
        cacheKey: String,
        compute: suspend (MediaWindowStreamer) -> MediaFingerprintResult?,
    ) -> MediaFingerprintResult? = { _, _ -> null },
    val loadSiblingSidecar: suspend (suffixes: List<String>, maxBytes: Long) -> SidecarFile? = { _, _ -> null },
    val externalAttachments: List<ExternalDanmakuAttachment> = emptyList(),
)

public data class DanmakuMatchHit(
    val sourceId: String,
    val itemId: String,
    val seriesId: String? = null,
    val seriesTitle: String = "",
    val itemTitle: String = "",
    val shiftSec: Int = 0,
    val origin: DanmakuMatchOrigin = DanmakuMatchOrigin(MatchOriginKind.NONE),
    val ambiguous: Boolean = false,
    val confidence: MatchConfidence = if (ambiguous) MatchConfidence.LOW else MatchConfidence.HIGH,
    val episodeOrdinal: Int? = null,
    /** 本地旁挂/直出源可直接附带已解析弹幕，消除二次读盘。 */
    val preloadedItems: List<DanmakuItem>? = null,
    /** 向跨扩展只读总线发布的标准线索（如 `StandardHintKeys.SERIES_TITLE` / `ext_id:*`）。 */
    val publishedHints: Map<String, String> = emptyMap(),
)

public data class DanmakuMatchOutcome(
    val hit: DanmakuMatchHit? = null,
    val error: DanmakuSourceError? = null,
    /** 低置信静音时透传的疑似作品候选（供抽屉内联芯片与手动弹窗预填，免二次搜索）。 */
    val suggestedCandidates: List<DanmakuSeriesCandidate> = emptyList(),
    /** 单步条目源在低置信静音时透传的疑似分集/条目候选。 */
    val suggestedItems: List<DanmakuItemCandidate> = emptyList(),
    val lowConfidenceSkipped: Boolean = false,
)

/**
 * 第三方弹幕源纯 JVM 契约：
 * 实现本接口并通过 `ServiceLoader<DanmakuSourceFactory>` 注册即可零样板代码接入 UvU 弹幕引擎、
 * 多源优先级回落调度、按源隔离绑定与域级显式置空、声明式设置与加密备份。
 */
public interface DanmakuSource {
    public val sourceId: String
    public val displayName: LocalizedText
    public val defaultPriority: Int get() = 100
    public val capabilities: DanmakuSourceCapabilities
    public val settingsSchema: SourceSettingsSchema get() = SourceSettingsSchema()
    public val isConfigured: Boolean get() = true
    public val supportsConnectionTest: Boolean get() = false

    public suspend fun onSettingsChanged(values: Map<String, String>, secrets: Map<String, String>) {}

    public fun validateSettings(values: Map<String, String>, secrets: Map<String, String>): List<SourceSettingsValidationError> =
        emptyList()

    public suspend fun testConnection(
        values: Map<String, String>,
        secrets: Map<String, String>,
    ): SourceConnectionTestResult? = null

    public suspend fun autoMatch(context: DanmakuMatchContext): DanmakuMatchOutcome

    public suspend fun matchFromFolderBinding(
        binding: DanmakuFolderBinding,
        context: DanmakuMatchContext,
    ): DanmakuMatchOutcome = DanmakuMatchOutcome()

    public suspend fun matchFromHints(context: DanmakuMatchContext): DanmakuMatchOutcome = DanmakuMatchOutcome()

    public suspend fun fetchDanmaku(itemId: String): Result<List<DanmakuItem>>

    public suspend fun searchSeries(keyword: String): Result<List<DanmakuSeriesCandidate>> = Result.success(emptyList())

    public suspend fun listSeriesItems(seriesId: String): Result<List<DanmakuItemCandidate>> = Result.success(emptyList())

    public suspend fun searchItems(keyword: String): Result<List<DanmakuItemCandidate>> = Result.success(emptyList())

    public suspend fun resolveDirectId(rawInput: String): Result<DanmakuItemCandidate?> = Result.success(null)

    public suspend fun resolveAdditionalHints(hit: DanmakuMatchHit): Map<String, String> = emptyMap()

    public fun classifyError(t: Throwable?): DanmakuSourceError? =
        t?.let { DanmakuSourceError.Network(it.message ?: "Network error") }

    /** 用户主动触发重试/手动匹配/重新匹配或切换网络时，通知源清除本地瞬时熔断/冷却状态以便立即重新探测。 */
    public suspend fun resetTransientHealth() {}

    public fun close() {}
}

/** `META-INF/services/io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceFactory` 服务发现工厂。 */
public interface DanmakuSourceFactory {
    public val sourceId: String
    public val displayName: LocalizedText
    public val defaultPriority: Int get() = 100
    public val defaultEnabled: Boolean get() = true
    public fun create(context: SourceRuntimeContext): DanmakuSource
}
