package io.github.beingnoability.uvuplayer.core.security

/** 版本化密文统一前缀；数据库/设置中只允许此前缀或空值，不把平台密钥材料写入应用文件。 */
const val PROTECTED_CREDENTIAL_PREFIX = "uvu-sec:v1:"

/** 凭据保护失败只暴露安全的固定消息，cause 不进入 UI/日志字符串。 */
class CredentialProtectionException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** Android Keystore 平台抽象。purpose 用作 AAD/附加熵，防密文跨字段替换。 */
interface CredentialCipher {
    fun isProtected(value: String): Boolean = value.startsWith(PROTECTED_CREDENTIAL_PREFIX)
    fun protect(purpose: String, plaintext: String): String
    fun unprotect(purpose: String, protectedValue: String): String
}

/** 敏感设置独立于普通 Settings 快照的持久化接口。 */
interface SecretStorage {
    suspend fun getString(key: String): String?
    suspend fun putString(key: String, value: String)
    suspend fun remove(key: String)
}

/**
 * 扩展插件强制命名空间隔离密文存储装饰器：
 * 所有密文 key 强制加上 `ext.<pluginId>:` 前缀，防止跨插件与宿主凭据 key 碰撞及意外串读（进程内扩展仍属受信任代码）。
 */
class NamespacedSecretStorage(
    private val delegate: SecretStorage,
    val namespacePrefix: String,
) : SecretStorage {
    init {
        require(namespacePrefix.isNotBlank()) { "namespacePrefix 不能为空" }
    }

    private fun scopedKey(key: String): String {
        require(key.isNotEmpty()) { "SecretStorage key 不能为空" }
        return "$namespacePrefix$key"
    }

    override suspend fun getString(key: String): String? = delegate.getString(scopedKey(key))

    override suspend fun putString(key: String, value: String) {
        delegate.putString(scopedKey(key), value)
    }

    override suspend fun remove(key: String) {
        delegate.remove(scopedKey(key))
    }
}
