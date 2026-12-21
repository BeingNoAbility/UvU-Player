package io.github.beingnoability.uvuplayer.core.security

import io.github.beingnoability.uvuplayer.core.platform.Storage
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EncryptedSecretStorageTest {

    @Test
    fun `encrypts on put, decrypts on get, and rejects unprotected or broken values with CredentialProtectionException`() = runBlocking {
        val rawStorage = InMemoryStorage()
        var failKeystore = false
        val cipher = object : CredentialCipher {
            override fun protect(purpose: String, plaintext: String): String {
                if (failKeystore) throw IllegalStateException("keystore locked")
                return "$PROTECTED_CREDENTIAL_PREFIX$purpose|$plaintext"
            }

            override fun unprotect(purpose: String, protectedValue: String): String {
                if (failKeystore) throw IllegalStateException("keystore locked")
                if (!isProtected(protectedValue)) throw CredentialProtectionException("unprotected")
                val body = protectedValue.removePrefix(PROTECTED_CREDENTIAL_PREFIX)
                val prefix = "$purpose|"
                if (!body.startsWith(prefix)) throw CredentialProtectionException("purpose mismatch")
                return body.removePrefix(prefix)
            }
        }
        val secrets = EncryptedSecretStorage(rawStorage, cipher)

        assertNull(secrets.getString("token"))
        secrets.putString("token", "my-secret")
        val storedRaw = rawStorage.getString("credential.token", null)
        assertTrue(storedRaw != null && storedRaw.startsWith(PROTECTED_CREDENTIAL_PREFIX))
        assertEquals("my-secret", secrets.getString("token"))

        // Keystore unavailable -> throws safe CredentialProtectionException
        failKeystore = true
        assertFailsWith<CredentialProtectionException> { secrets.getString("token") }
        assertFailsWith<CredentialProtectionException> { secrets.putString("token", "new") }

        // Unprotected raw plaintext value in storage is NOT returned or auto-migrated
        failKeystore = false
        rawStorage.putString("credential.raw", "legacy-plaintext")
        assertFailsWith<CredentialProtectionException> { secrets.getString("raw") }
        assertEquals("legacy-plaintext", rawStorage.getString("credential.raw", null))

        secrets.remove("token")
        assertNull(secrets.getString("token"))
    }

    private class InMemoryStorage : Storage {
        private val map = ConcurrentHashMap<String, Any?>()
        override suspend fun getString(key: String, default: String?): String? = map[key] as? String ?: default
        override suspend fun putString(key: String, value: String) { map[key] = value }
        override suspend fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
        override suspend fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override suspend fun getInt(key: String, default: Int): Int = map[key] as? Int ?: default
        override suspend fun putInt(key: String, value: Int) { map[key] = value }
        override suspend fun remove(key: String) { map.remove(key) }
    }
}
