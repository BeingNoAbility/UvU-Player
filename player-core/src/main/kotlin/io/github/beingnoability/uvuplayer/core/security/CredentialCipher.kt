package io.github.beingnoability.uvuplayer.core.security

import io.github.beingnoability.uvuplayer.core.platform.Storage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 用平台 cipher 加密后复用现有原子 Storage；磁盘只存 versioned envelope。
 * 当设备 Keystore 不可用或密文损坏时统一抛出 [CredentialProtectionException] 由调用方安全降级。
 */
class EncryptedSecretStorage(
    private val storage: Storage,
    private val cipher: CredentialCipher,
) : SecretStorage {

    override suspend fun getString(key: String): String? {
        val stored = storage.getString(storageKey(key), null) ?: return null
        return try {
            withContext(Dispatchers.Default) {
                cipher.unprotect(purpose(key), stored)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            throw CredentialProtectionException("Unable to decrypt stored credentials; please re-enter", error)
        }
    }

    override suspend fun putString(key: String, value: String) {
        storage.putString(storageKey(key), protectValue(key, value))
    }

    private suspend fun protectValue(key: String, value: String): String {
        return try {
            withContext(Dispatchers.Default) {
                cipher.protect(purpose(key), value)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            throw CredentialProtectionException("Unable to save credentials; please try again later", error)
        }
    }

    override suspend fun remove(key: String) {
        storage.remove(storageKey(key))
    }

    private fun storageKey(key: String): String = "credential.$key"
    private fun purpose(key: String): String = "settings:$key"
}
