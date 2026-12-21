package io.github.beingnoability.uvuplayer.core.security

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal interface EncryptedConnectionStore<T> {
    suspend fun loadAll(): List<T>
    suspend fun replaceAll(connections: List<T>)
}

/**
 * SMB 与 WebDAV 共用的加密连接仓库模板：
 * - 单一 [mutationMutex] 串行保护读写与整表事务替换；
 * - 严格保持 `$purposePrefix:$id:password` 作为 Keystore AAD（防跨类型/跨连接密文替换）；
 * - 密钥不可用或密文损坏时原样保留底层密文、对外暴露空密码并置 `credentialUnavailable = true`，
 *   其他连接的增删改绝不覆盖或清空已损坏凭据。
 */
internal class EncryptedConnectionRepository<T>(
    private val store: EncryptedConnectionStore<T>,
    private val credentialCipher: CredentialCipher,
    private val purposePrefix: String,
    private val idOf: (T) -> String,
    private val passwordOf: (T) -> String,
    private val isCredentialUnavailable: (T) -> Boolean,
    private val normalize: (T) -> T,
    private val withCredentialState: (item: T, password: String, credentialUnavailable: Boolean) -> T,
) {
    private val mutationMutex = Mutex()

    suspend fun loadAll(): List<T> = withContext(Dispatchers.IO) {
        mutationMutex.withLock { loadDecodedLocked().exposed }
    }

    suspend fun saveAll(
        connections: List<T>,
        validate: (T) -> T,
    ) {
        withContext(Dispatchers.IO) {
            mutationMutex.withLock {
                val current = loadDecodedLocked()
                val validated = connections.map(validate)
                store.replaceAll(validated.map { encodeForStorage(it, current) })
            }
        }
    }

    suspend fun add(
        connection: T,
        unavailableMessage: String,
        validate: (T) -> T,
    ): List<T> = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            require(!isCredentialUnavailable(connection)) { unavailableMessage }
            val current = loadDecodedLocked()
            val normalized = validate(connection)
            val targetId = idOf(normalized)
            val updated = current.exposed.toMutableList().apply {
                removeAll { idOf(it) == targetId }
                add(normalized)
            }
            store.replaceAll(updated.map { encodeForStorage(it, current) })
            updated
        }
    }

    suspend fun update(
        connection: T,
        unavailableMessage: String,
        validate: (T) -> T,
    ): List<T> = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            require(!isCredentialUnavailable(connection)) { unavailableMessage }
            val current = loadDecodedLocked()
            val normalized = validate(connection)
            val targetId = idOf(normalized)
            val updated = current.exposed.toMutableList()
            val index = updated.indexOfFirst { idOf(it) == targetId }
            if (index >= 0) {
                updated[index] = normalized
                store.replaceAll(updated.map { encodeForStorage(it, current) })
            }
            updated
        }
    }

    suspend fun remove(id: String): List<T> = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val current = loadDecodedLocked()
            val exposed = current.exposed.filterNot { idOf(it) == id }
            val stored = current.stored.filterNot { idOf(it) == id }
            store.replaceAll(stored)
            exposed
        }
    }

    private suspend fun loadDecodedLocked(): DecodedConnections<T> {
        val raw = store.loadAll()
        val exposed = ArrayList<T>(raw.size)
        val stored = ArrayList<T>(raw.size)
        raw.forEach { rawConnection ->
            val normalized = normalize(rawConnection)
            val id = idOf(normalized)
            val rawPassword = passwordOf(normalized)
            if (rawPassword.isEmpty()) {
                exposed += withCredentialState(normalized, "", false)
                stored += withCredentialState(normalized, "", false)
            } else if (credentialCipher.isProtected(rawPassword)) {
                try {
                    val decrypted = credentialCipher.unprotect(passwordPurpose(id), rawPassword)
                    exposed += withCredentialState(normalized, decrypted, false)
                    stored += withCredentialState(normalized, rawPassword, false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    exposed += withCredentialState(normalized, "", true)
                    stored += withCredentialState(normalized, rawPassword, false)
                }
            } else {
                // 非空但未携带密文前缀的异常记录按凭据不可用处理，绝不将未受保护载荷当作有效密码暴露
                exposed += withCredentialState(normalized, "", true)
                stored += withCredentialState(normalized, rawPassword, false)
            }
        }
        return DecodedConnections(exposed = exposed, stored = stored, idOf = idOf)
    }

    private fun encodeForStorage(item: T, current: DecodedConnections<T>): T {
        val normalized = normalize(item)
        val id = idOf(normalized)
        if (isCredentialUnavailable(normalized)) {
            return requireNotNull(current.storedById[id]) { "找不到需保留的失效凭据" }
        }
        val existing = current.exposedById[id]
        val existingStored = current.storedById[id]
        val rawPassword = passwordOf(normalized)
        val protectedPassword = if (
            existing != null && !isCredentialUnavailable(existing) && passwordOf(existing) == rawPassword
        ) {
            existingStored?.let(passwordOf).orEmpty()
        } else {
            rawPassword.takeIf { it.isNotEmpty() }?.let {
                credentialCipher.protect(passwordPurpose(id), it)
            }.orEmpty()
        }
        return withCredentialState(normalized, protectedPassword, false)
    }

    private fun passwordPurpose(id: String): String = "$purposePrefix:$id:password"

    private class DecodedConnections<T>(
        val exposed: List<T>,
        val stored: List<T>,
        idOf: (T) -> String,
    ) {
        val exposedById: Map<String, T> = exposed.associateBy(idOf)
        val storedById: Map<String, T> = stored.associateBy(idOf)
    }
}
