package io.github.beingnoability.uvuplayer.ext.settings

import io.github.beingnoability.uvuplayer.ext.runtime.SourceKeyValueStore
import io.github.beingnoability.uvuplayer.ext.runtime.SourceSecretStore

/** 双语文本描述符，纯 JVM 源无需依赖 Android `R.string` 即可提供中英双语文案。 */
public data class LocalizedText(
    val en: String,
    val zh: String,
) {
    public fun resolve(isChinese: Boolean): String = if (isChinese) zh else en
}

public data class SettingChoiceOption(
    val value: String,
    val label: LocalizedText,
)

/** 声明式字段条件显隐规则：当 [fieldKey] 当前值命中 [expectedValues] 时展示本字段。 */
public data class FieldVisibilityCondition(
    val fieldKey: String,
    val expectedValues: Set<String>,
)

/**
 * 极简声明式源配置 Schema（仅 6 种原子字段）：
 * 宿主自动负责 Mobile / TV 10-foot 控件渲染、校验、命名空间持久化与加密备份导出/导入闭环。
 */
public sealed interface SourceSettingField {
    public val key: String
    public val label: LocalizedText
    public val description: LocalizedText?
    public val visibleWhen: FieldVisibilityCondition?
    public val advanced: Boolean

    public data class Toggle(
        override val key: String,
        override val label: LocalizedText,
        override val description: LocalizedText? = null,
        val defaultValue: Boolean = false,
        override val visibleWhen: FieldVisibilityCondition? = null,
        override val advanced: Boolean = false,
    ) : SourceSettingField

    public data class Text(
        override val key: String,
        override val label: LocalizedText,
        override val description: LocalizedText? = null,
        val defaultValue: String = "",
        val placeholder: LocalizedText? = null,
        val maxLines: Int = 1,
        val multiline: Boolean = false,
        override val visibleWhen: FieldVisibilityCondition? = null,
        override val advanced: Boolean = false,
    ) : SourceSettingField

    public data class Secret(
        override val key: String,
        override val label: LocalizedText,
        override val description: LocalizedText? = null,
        val placeholder: LocalizedText? = null,
        override val visibleWhen: FieldVisibilityCondition? = null,
        override val advanced: Boolean = false,
    ) : SourceSettingField

    public data class HttpsEndpoint(
        override val key: String,
        override val label: LocalizedText,
        override val description: LocalizedText? = null,
        val defaultUrl: String = "",
        val placeholder: LocalizedText? = null,
        val allowSelfSignedToggleKey: String? = null,
        val allowSelfSignedLabel: LocalizedText? = null,
        val allowSelfSignedDefault: Boolean = false,
        override val visibleWhen: FieldVisibilityCondition? = null,
        override val advanced: Boolean = false,
    ) : SourceSettingField

    public data class SingleChoice(
        override val key: String,
        override val label: LocalizedText,
        override val description: LocalizedText? = null,
        val options: List<SettingChoiceOption>,
        val defaultValue: String,
        override val visibleWhen: FieldVisibilityCondition? = null,
        override val advanced: Boolean = false,
    ) : SourceSettingField

    public data class ReorderableSet(
        override val key: String,
        override val label: LocalizedText,
        override val description: LocalizedText? = null,
        val options: List<SettingChoiceOption>,
        val defaultOrder: List<String>,
        override val visibleWhen: FieldVisibilityCondition? = null,
        override val advanced: Boolean = false,
    ) : SourceSettingField
}

public fun SourceSettingField.isVisibleFor(
    values: Map<String, String>,
    defaults: Map<String, String> = emptyMap(),
): Boolean {
    val cond = visibleWhen ?: return true
    val current = values[cond.fieldKey] ?: defaults[cond.fieldKey].orEmpty()
    return current in cond.expectedValues
}

public data class SourceSettingsSchema(
    val fields: List<SourceSettingField> = emptyList(),
) {
    public fun isEmpty(): Boolean = fields.isEmpty()

    public fun nonSecretKeys(): Set<String> = buildSet {
        for (field in fields) {
            when (field) {
                is SourceSettingField.Secret -> Unit
                is SourceSettingField.HttpsEndpoint -> {
                    add(field.key)
                    field.allowSelfSignedToggleKey?.takeIf { it.isNotBlank() }?.let(::add)
                }
                else -> add(field.key)
            }
        }
    }

    public fun secretKeys(): Set<String> = fields
        .filterIsInstance<SourceSettingField.Secret>()
        .map { it.key }
        .toSet()

    public fun defaultValues(): Map<String, String> = buildMap {
        for (field in fields) {
            when (field) {
                is SourceSettingField.Toggle -> put(field.key, field.defaultValue.toString())
                is SourceSettingField.Text -> put(field.key, field.defaultValue)
                is SourceSettingField.Secret -> Unit
                is SourceSettingField.HttpsEndpoint -> {
                    put(field.key, field.defaultUrl)
                    field.allowSelfSignedToggleKey?.takeIf { it.isNotBlank() }?.let { toggleKey ->
                        put(toggleKey, field.allowSelfSignedDefault.toString())
                    }
                }
                is SourceSettingField.SingleChoice -> put(field.key, field.defaultValue)
                is SourceSettingField.ReorderableSet -> put(field.key, field.defaultOrder.joinToString(","))
            }
        }
    }
}

public data class SourceSettingsValidationError(
    val fieldKey: String,
    val message: LocalizedText,
)

/** 声明式扩展源连通性探测错误分类（供宿主与源统一区分鉴权 / 证书 / 超时 / 限流 / 配置错误）。 */
public enum class SourceConnectionErrorKind {
    AUTH_FAILED,
    TLS_ERROR,
    TIMEOUT,
    RATE_LIMITED,
    INVALID_CONFIG,
    NETWORK,
}

/** 声明式扩展源「测试连接」结果模型（纯 JVM，零 Android 依赖）。 */
public sealed interface SourceConnectionTestResult {
    public data class Success(
        val message: LocalizedText,
        val latencyMs: Long? = null,
    ) : SourceConnectionTestResult

    public data class Failure(
        val message: LocalizedText,
        val kind: SourceConnectionErrorKind = SourceConnectionErrorKind.NETWORK,
    ) : SourceConnectionTestResult
}

public data class SourceSettingsSnapshot(
    val values: Map<String, String>,
    val secrets: Map<String, String>,
)

/** 依据 [SourceSettingsSchema] 统一读写隔离的普通设置与加密密钥，自动支撑备份导出与导入。 */
public object SourceSettingsPersistence {
    public suspend fun load(
        schema: SourceSettingsSchema,
        kvStore: SourceKeyValueStore,
        secretStore: SourceSecretStore,
    ): SourceSettingsSnapshot {
        val defaults = schema.defaultValues()
        val values = LinkedHashMap<String, String>()
        for (key in schema.nonSecretKeys()) {
            values[key] = kvStore.getString(key) ?: defaults[key].orEmpty()
        }
        val secrets = LinkedHashMap<String, String>()
        for (key in schema.secretKeys()) {
            secrets[key] = secretStore.getString(key).orEmpty()
        }
        return SourceSettingsSnapshot(values = values, secrets = secrets)
    }

    public suspend fun save(
        schema: SourceSettingsSchema,
        kvStore: SourceKeyValueStore,
        secretStore: SourceSecretStore,
        values: Map<String, String>,
        secrets: Map<String, String>? = null,
    ) {
        val allowedValues = schema.nonSecretKeys()
        kvStore.edit {
            for (key in allowedValues) {
                val raw = values[key]
                if (raw != null) {
                    putString(key, raw)
                }
            }
        }
        if (secrets != null) {
            val allowedSecrets = schema.secretKeys()
            for (key in allowedSecrets) {
                if (key !in secrets) continue
                val secretValue = secrets[key].orEmpty()
                if (secretValue.isBlank()) {
                    secretStore.remove(key)
                } else {
                    secretStore.putString(key, secretValue)
                }
            }
        }
    }
}
