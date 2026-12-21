package io.github.beingnoability.uvuplayer.smb

import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.security.CredentialCipher
import io.github.beingnoability.uvuplayer.core.security.CredentialProtectionException
import io.github.beingnoability.uvuplayer.core.security.PROTECTED_CREDENTIAL_PREFIX
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import kotlinx.coroutines.runBlocking
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SmbConnectionRepositoryTest {
    @Test
    fun `新增连接只存密文且读取恢复明文`() = runBlocking {
        val store = FakeStore()
        val repository = SmbConnectionRepository(store, PurposeAwareCipher())

        val connection = sample("one", "secret")
        repository.add(connection)

        assertTrue(store.connections.single().password.startsWith(PROTECTED_CREDENTIAL_PREFIX))
        assertFalse(store.connections.single().password.contains("secret"))
        assertEquals(connection, repository.loadAll().single())
        assertFalse(connection.toString().contains("secret"))
        assertFalse(connection.toString().contains(connection.username))
    }

    @Test
    fun `既有 smb AAD purpose 密文可零损解密且跨 ID 或跨类型密文被拒绝`() = runBlocking {
        val cipher = PurposeAwareCipher()
        val validCiphertext = cipher.protect("smb:nas1:password", "real-pass")
        val wrongIdCiphertext = cipher.protect("smb:other:password", "stolen-pass")
        val wrongTypeCiphertext = cipher.protect("webdav:nas3:password", "cross-type")
        val store = FakeStore(
            mutableListOf(
                sample("nas1", validCiphertext),
                sample("nas2", wrongIdCiphertext),
                sample("nas3", wrongTypeCiphertext),
            ),
        )
        val repository = SmbConnectionRepository(store, cipher)

        val loaded = repository.loadAll()
        assertEquals("real-pass", loaded.first { it.id == "nas1" }.password)
        assertFalse(loaded.first { it.id == "nas1" }.credentialUnavailable)

        assertEquals("", loaded.first { it.id == "nas2" }.password)
        assertTrue(loaded.first { it.id == "nas2" }.credentialUnavailable)

        assertEquals("", loaded.first { it.id == "nas3" }.password)
        assertTrue(loaded.first { it.id == "nas3" }.credentialUnavailable)
    }

    @Test
    fun `删除其他连接时损坏密文原样保留`() = runBlocking {
        val cipher = PurposeAwareCipher()
        val broken = PROTECTED_CREDENTIAL_PREFIX + "broken"
        val validRemove = cipher.protect("smb:remove:password", "plain")
        val store = FakeStore(mutableListOf(sample("broken", broken), sample("remove", validRemove)))
        val repository = SmbConnectionRepository(store, cipher)

        val loaded = repository.loadAll()
        assertTrue(loaded.first { it.id == "broken" }.credentialUnavailable)
        repository.remove("remove")

        assertEquals(broken, store.connections.single().password)
        assertTrue(repository.loadAll().single().credentialUnavailable)
    }

    @Test
    fun `添加和编辑其他连接时损坏密文原样保留`() = runBlocking {
        val cipher = PurposeAwareCipher()
        val broken = PROTECTED_CREDENTIAL_PREFIX + "broken"
        val validEdit = cipher.protect("smb:edit:password", "old")
        val store = FakeStore(mutableListOf(sample("broken", broken), sample("edit", validEdit)))
        val repository = SmbConnectionRepository(store, cipher)

        repository.add(sample("added", "new"))
        repository.update(sample("edit", "updated"))

        assertEquals(broken, store.connections.first { it.id == "broken" }.password)
        assertTrue(repository.loadAll().first { it.id == "broken" }.credentialUnavailable)
        assertEquals("updated", repository.loadAll().first { it.id == "edit" }.password)
    }

    @Test
    fun `重新输入密码可修复损坏凭据`() = runBlocking {
        val store = FakeStore(mutableListOf(sample("broken", PROTECTED_CREDENTIAL_PREFIX + "broken")))
        val repository = SmbConnectionRepository(store, PurposeAwareCipher())
        val unavailable = repository.loadAll().single()

        repository.update(unavailable.copy(password = "replacement", credentialUnavailable = false))

        assertFalse(repository.loadAll().single().credentialUnavailable)
        assertEquals("replacement", repository.loadAll().single().password)
        assertFalse(store.connections.single().password.contains("replacement"))
    }

    @Test
    fun `SmbProxyFileDescriptorAccess prepare 复用 PreparedPlaybackTarget 预解析句柄零二次查库`() = runBlocking {
        var loadCount = 0
        val cipher = PurposeAwareCipher()
        val store = object : SmbConnectionStore {
            private var items = mutableListOf(sample("c1", cipher.protect("smb:c1:password", "secret-pass")))
            override suspend fun loadAll(): List<SmbConnection> {
                loadCount++
                return items.toList()
            }
            override suspend fun replaceAll(connections: List<SmbConnection>) {
                items = connections.toMutableList()
            }
        }
        val repo = SmbConnectionRepository(store, cipher)
        val access = SmbProxyFileDescriptorAccess(
            storageManagerProvider = { error("StorageManager should not be touched during prepare") },
            repository = repo,
        )
        val preResolved = sample("c1", "secret-pass")
        val target = PreparedPlaybackTarget(
            url = SmbPlaybackLocator("c1", "Anime/Ep01.mkv").toUrl(),
            providerId = "SMB",
            sourceKind = MediaSourceKind.SMB,
            remoteFdContext = preResolved,
        )

        // toString 严格脱敏，绝不打印预解析句柄中的凭据或主机信息
        val rendered = target.toString()
        assertFalse(rendered.contains("secret-pass"))
        assertFalse(rendered.contains("viewer"))
        assertFalse(rendered.contains("192.0.2.1"))

        access.prepare(target)
        assertEquals(0, loadCount)
        assertEquals(preResolved, access.resolveCachedConnection("c1"))

        // 缺少预解析句柄时仍可兜底查库
        access.clearResolvedCache()
        access.prepare(target.copy(remoteFdContext = null))
        assertEquals(1, loadCount)
        assertEquals("secret-pass", access.resolveCachedConnection("c1")?.password)
    }

    private fun sample(id: String, password: String) = SmbConnection(
        id = id,
        name = "NAS",
        host = "192.0.2.1",
        share = "media",
        username = "viewer",
        password = password,
    )

    private class FakeStore(
        var connections: MutableList<SmbConnection> = mutableListOf(),
    ) : SmbConnectionStore {
        override suspend fun loadAll(): List<SmbConnection> = connections.toList()

        override suspend fun replaceAll(connections: List<SmbConnection>) {
            this.connections = connections.toMutableList()
        }
    }

    private class PurposeAwareCipher : CredentialCipher {
        override fun protect(purpose: String, plaintext: String): String {
            val payload = Base64.getEncoder().encodeToString("$purpose|$plaintext".toByteArray(Charsets.UTF_8))
            return PROTECTED_CREDENTIAL_PREFIX + payload
        }

        override fun unprotect(purpose: String, protectedValue: String): String {
            if (!isProtected(protectedValue)) throw CredentialProtectionException("not protected")
            val raw = try {
                String(Base64.getDecoder().decode(protectedValue.removePrefix(PROTECTED_CREDENTIAL_PREFIX)), Charsets.UTF_8)
            } catch (t: Throwable) {
                throw CredentialProtectionException("decode failed", t)
            }
            val sep = raw.indexOf('|')
            if (sep < 0 || raw.substring(0, sep) != purpose) {
                throw CredentialProtectionException("purpose mismatch")
            }
            return raw.substring(sep + 1)
        }
    }
}
