package io.github.beingnoability.uvuplayer.webdav

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import io.github.beingnoability.uvuplayer.core.security.CredentialCipher
import io.github.beingnoability.uvuplayer.core.security.CredentialProtectionException
import io.github.beingnoability.uvuplayer.core.security.PROTECTED_CREDENTIAL_PREFIX
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.playback.UvuPureDatabase
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class TestCredentialCipher : CredentialCipher {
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

class WebDavConnectionRepositoryTest {

    @Test
    fun `既有 webdav AAD 密文零损解密且损坏密文或跨用途密文不会降级为匿名连接`() = runBlocking {
        val directory = Files.createTempDirectory("uvu-webdav-security-aad-")
        val databaseFile = directory.resolve("connections.db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${databaseFile.toAbsolutePath()}")
        try {
            UvuPureDatabase.Schema.create(driver)
            val database = UvuPureDatabase(driver)
            val cipher = TestCredentialCipher()
            val repository = WebDavConnectionRepository(database, cipher)
            database.webdavQueries.insert(
                id = "valid-aad",
                name = "既有连接",
                base_url = "https://example.invalid/dav",
                username = "dav-user",
                password = cipher.protect("webdav:valid-aad:password", "dav pass"),
                sort_order = 0,
                allow_insecure_tls = 0L,
            )
            val brokenCiphertext = PROTECTED_CREDENTIAL_PREFIX + "not-valid-dpapi"
            database.webdavQueries.insert(
                id = "broken",
                name = "损坏连接",
                base_url = "https://example.invalid/broken",
                username = "broken-user",
                password = brokenCiphertext,
                sort_order = 1,
                allow_insecure_tls = 0L,
            )
            database.webdavQueries.insert(
                id = "cross-purpose",
                name = "跨用途密文",
                base_url = "https://example.invalid/cross",
                username = "cross-user",
                password = cipher.protect("smb:cross-purpose:password", "wrong-aad"),
                sort_order = 2,
                allow_insecure_tls = 0L,
            )

            val loaded = repository.loadAll()

            assertEquals("https://example.invalid/dav", loaded[0].baseUrl)
            assertEquals("dav-user", loaded[0].username)
            assertEquals("dav pass", loaded[0].password)
            assertFalse(loaded[0].credentialUnavailable)

            assertEquals("", loaded[1].password)
            assertTrue(loaded[1].credentialUnavailable)
            assertFalse(loaded[1].toString().contains("broken-user-password"))
            assertEquals(
                brokenCiphertext,
                database.webdavQueries.listAll { id, _, _, _, password, _, _ -> id to password }
                    .executeAsList().single { it.first == "broken" }.second,
            )

            assertEquals("", loaded[2].password)
            assertTrue(loaded[2].credentialUnavailable)
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `连接地址和非密码字段会统一规范化`() = runBlocking {
        val directory = Files.createTempDirectory("uvu-webdav-normalization-")
        val databaseFile = directory.resolve("connections.db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${databaseFile.toAbsolutePath()}")
        try {
            UvuPureDatabase.Schema.create(driver)
            val database = UvuPureDatabase(driver)
            val cipher = TestCredentialCipher()
            val repository = WebDavConnectionRepository(database, cipher)

            database.webdavQueries.insert(
                id = "trimmed",
                name = "  主服务器  ",
                base_url = "https://example.invalid/dav\n",
                username = "  dav-user\t",
                password = cipher.protect("webdav:trimmed:password", " secret "),
                sort_order = 0,
                allow_insecure_tls = 0L,
            )

            assertEquals(
                listOf(
                    WebDavConnection(
                        id = "trimmed",
                        name = "主服务器",
                        baseUrl = "https://example.invalid/dav",
                        username = "dav-user",
                        password = " secret ",
                    ),
                ),
                repository.loadAll(),
            )
            assertTrue(database.persistedPasswords().single().startsWith(PROTECTED_CREDENTIAL_PREFIX))
            assertFalse(database.persistedPasswords().single().contains(" secret "))

            val saved = connection("saved", "  保存连接  ").copy(
                baseUrl = " https://example.invalid/saved/\n",
                username = " saved-user ",
                password = " saved-secret ",
            )
            repository.save(listOf(saved))
            assertEquals(listOf("https://example.invalid/saved"), database.persistedBaseUrls())

            val added = connection("added", "  新增连接  ").copy(
                baseUrl = "https://example.invalid/added/\r\n",
                username = " added-user ",
                password = " added-secret ",
            )
            assertEquals(
                listOf(saved.normalizedForAssertion(), added.normalizedForAssertion()),
                repository.add(added),
            )
            assertEquals(
                listOf("https://example.invalid/saved", "https://example.invalid/added"),
                database.persistedBaseUrls(),
            )

            val updated = added.copy(
                name = "  更新连接  ",
                baseUrl = "\thttps://example.invalid/updated///\n",
                username = " updated-user\r\n",
                password = " updated-secret ",
            )
            assertEquals(
                listOf(saved.normalizedForAssertion(), updated.normalizedForAssertion()),
                repository.update(updated),
            )
            assertEquals(
                listOf("https://example.invalid/saved", "https://example.invalid/updated"),
                database.persistedBaseUrls(),
            )
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `WebDAV 连接按顺序持久化到统一数据库并支持增删改`() = runBlocking {
        val directory = Files.createTempDirectory("uvu-webdav-database-")
        val databaseFile = directory.resolve("connections.db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${databaseFile.toAbsolutePath()}")
        try {
            UvuPureDatabase.Schema.create(driver)
            val database = UvuPureDatabase(driver)
            val repository = WebDavConnectionRepository(database, TestCredentialCipher())
            val first = connection("first", "主服务器")
            val second = connection("second", "备用服务器")

            assertEquals(listOf(first), repository.add(first))
            val firstCiphertext = database.persistedPassword("first")
            assertEquals(listOf(first, second), repository.add(second))
            assertEquals(firstCiphertext, database.persistedPassword("first"))

            assertFailsWith<IllegalStateException> {
                repository.playbackHeaders(first.id, "https://attacker.invalid/video.mkv")
            }

            val updated = first.copy(name = "主服务器（更新）", password = "new-password")
            assertEquals(listOf(updated, second), repository.update(updated))
            assertEquals(listOf(updated, second), repository.loadAll())
            assertTrue(database.persistedPasswords().all { it.startsWith(PROTECTED_CREDENTIAL_PREFIX) })
            assertTrue(database.persistedPasswords().none { it.contains("password") })

            assertEquals(listOf(updated), repository.remove(second.id))
            assertEquals(listOf(updated), repository.loadAll())
            assertFalse(
                WebDavConnection(
                    id = "string",
                    name = "测试",
                    baseUrl = "https://url-user:url-pass@example.invalid/dav",
                    username = "user",
                    password = "to-string-canary",
                ).toString().contains("to-string-canary"),
            )
            assertFalse(
                WebDavConnection(
                    id = "string",
                    name = "测试",
                    baseUrl = "https://url-user:url-pass@example.invalid/dav",
                    username = "user",
                    password = "to-string-canary",
                ).toString().contains("url-user:url-pass"),
            )
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `HTTP 连接新增时必须明确授权`() = runBlocking {
        val store = InMemoryWebDavConnectionStore()
        val repository = WebDavConnectionRepository(store, TestCredentialCipher())
        val cleartext = connection("http", "明文服务器").copy(
            baseUrl = " http://192.168.1.20:8080/dav/ ",
        )
        val normalized = cleartext.copy(baseUrl = "http://192.168.1.20:8080/dav")

        assertFailsWith<IllegalArgumentException> { repository.add(cleartext) }
        assertTrue(store.loadAll().isEmpty())

        assertEquals(
            listOf(normalized),
            repository.add(cleartext, allowCleartext = true),
        )
        assertEquals(listOf(normalized), repository.loadAll())
    }

    @Test
    fun `HTTP 连接批量保存默认拒绝且不修改原快照`() = runBlocking {
        val store = InMemoryWebDavConnectionStore()
        val repository = WebDavConnectionRepository(store, TestCredentialCipher())
        val original = connection("https", "加密服务器")
        val cleartext = connection("http", "明文服务器").copy(
            baseUrl = "http://192.168.1.20/dav",
        )

        repository.add(original)
        assertFailsWith<IllegalArgumentException> { repository.save(listOf(cleartext)) }
        assertEquals(listOf(original), repository.loadAll())

        repository.save(listOf(cleartext), allowCleartext = true)
        assertEquals(listOf(cleartext), repository.loadAll())
    }

    @Test
    fun `HTTP 连接更新时必须再次明确授权`() = runBlocking {
        val store = InMemoryWebDavConnectionStore()
        val repository = WebDavConnectionRepository(store, TestCredentialCipher())
        val cleartext = connection("http", "明文服务器").copy(
            baseUrl = "http://192.168.1.20/dav",
        )
        val updated = cleartext.copy(name = "更新后的明文服务器")

        repository.add(cleartext, allowCleartext = true)
        assertFailsWith<IllegalArgumentException> { repository.update(updated) }
        assertEquals(listOf(cleartext), repository.loadAll())

        assertEquals(
            listOf(updated),
            repository.update(updated, allowCleartext = true),
        )
    }

    @Test
    fun `非法 WebDAV 地址不能保存`() = runBlocking {
        val store = InMemoryWebDavConnectionStore()
        val repository = WebDavConnectionRepository(store, TestCredentialCipher())
        val original = connection("https", "加密服务器")
        repository.add(original)

        listOf(
            "ftp://example.invalid/dav",
            "https://",
            "https://user:secret@example.invalid/dav",
            "https://example.invalid/dav?token=value",
            "https://example.invalid/dav#directory",
        ).forEach { invalidUrl ->
            assertFailsWith<IllegalArgumentException> {
                repository.add(connection("invalid", "非法地址").copy(baseUrl = invalidUrl))
            }
        }
        assertEquals(listOf(original), repository.loadAll())
    }

    private fun connection(id: String, name: String) = WebDavConnection(
        id = id,
        name = name,
        baseUrl = "https://example.invalid/$id",
        username = "user-$id",
        password = "password-$id",
    )

    private fun WebDavConnection.normalizedForAssertion() = copy(
        name = name.trim(),
        baseUrl = baseUrl.trim().trimEnd('/'),
        username = username.trim(),
    )

    @Test
    fun `playbackHeaders 显式默认端口视为同源不拒绝`() = runBlocking {
        // N-2 背景: 服务器返回显式 :443 的绝对 href 时, 旧 urlOrigin 字符串截断比较
        // "https://host" vs "https://host:443" 误判不同源 -> 独立播放器重建认证头失败。
        // 修复后与 webDavUrlsHaveSameOrigin 同判定(端口归一)。
        val directory = Files.createTempDirectory("uvu-webdav-origin-port-")
        val databaseFile = directory.resolve("connections.db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${databaseFile.toAbsolutePath()}")
        try {
            UvuPureDatabase.Schema.create(driver)
            val database = UvuPureDatabase(driver)
            val repository = WebDavConnectionRepository(database, TestCredentialCipher())
            repository.save(
                listOf(WebDavConnection("c1", "连接", "https://host/dav", "user", "pass")),
                allowCleartext = false,
            )

            // 不抛"不同源"异常即通过; 返回认证头
            val headers = repository.playbackHeaders("c1", "https://host:443/dav/anime/01.mkv")
            assertTrue("Authorization" in headers, "应返回认证头: $headers")
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `playbackHeaders 跨源与 userinfo 播放地址仍拒绝`() {
        runBlocking {
            val directory = Files.createTempDirectory("uvu-webdav-origin-reject-")
            val databaseFile = directory.resolve("connections.db")
            val driver = JdbcSqliteDriver("jdbc:sqlite:${databaseFile.toAbsolutePath()}")
            try {
                UvuPureDatabase.Schema.create(driver)
                val database = UvuPureDatabase(driver)
                val repository = WebDavConnectionRepository(database, TestCredentialCipher())
                repository.save(
                    listOf(WebDavConnection("c1", "连接", "https://host/dav", "user", "pass")),
                    allowCleartext = false,
                )

                // 跨源: 拒绝(凭据不得发往未配置目标)
                assertFailsWith<IllegalStateException> {
                    repository.playbackHeaders("c1", "https://other.example/dav/x")
                }
                // userinfo 注入: 拒绝(urlOrigin 的 '@' 语义保留)
                assertFailsWith<IllegalStateException> {
                    repository.playbackHeaders("c1", "https://evil@host:443/dav/x")
                }
            } finally {
                driver.close()
                directory.toFile().deleteRecursively()
            }
        }
    }

    private fun UvuPureDatabase.persistedBaseUrls(): List<String> =
        webdavQueries.listAll { _, _, baseUrl, _, _, _, _ -> baseUrl }.executeAsList()

    private fun UvuPureDatabase.persistedPasswords(): List<String> =
        webdavQueries.listAll { _, _, _, _, password, _, _ -> password }.executeAsList()

    private fun UvuPureDatabase.persistedPassword(id: String): String =
        webdavQueries.listAll { storedId, _, _, _, password, _, _ -> storedId to password }
            .executeAsList().single { it.first == id }.second

    @Test
    fun `SQLDelight v1 到 v2 迁移无缝新增 allow_insecure_tls 列并保留旧连接为严格校验证书`() = runBlocking {
        assertEquals(2L, UvuPureDatabase.Schema.version)
        val directory = Files.createTempDirectory("uvu-webdav-migration-v1-v2-")
        val databaseFile = directory.resolve("legacy.db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${databaseFile.toAbsolutePath()}")
        try {
            // 构造真实 v1 建表（不含 allow_insecure_tls 列）并写入历史连接行
            driver.execute(
                identifier = null,
                sql = """
                    CREATE TABLE WebDavConnectionEntity (
                        id TEXT NOT NULL PRIMARY KEY,
                        name TEXT NOT NULL,
                        base_url TEXT NOT NULL,
                        username TEXT NOT NULL,
                        password TEXT NOT NULL,
                        sort_order INTEGER NOT NULL
                    )
                """.trimIndent(),
                parameters = 0,
            )
            val cipher = TestCredentialCipher()
            val protectedPwd = cipher.protect("webdav:legacy-1:password", "old-pass")
            driver.execute(
                identifier = null,
                sql = "INSERT INTO WebDavConnectionEntity (id, name, base_url, username, password, sort_order) VALUES ('legacy-1', '旧连接', 'https://nas.example.invalid/dav', 'admin', '$protectedPwd', 0)",
                parameters = 0,
            )

            // 执行真实 SQLDelight 1 -> 2 迁移脚本
            UvuPureDatabase.Schema.migrate(driver, 1L, 2L)

            val database = UvuPureDatabase(driver)
            val repository = WebDavConnectionRepository(database, cipher)
            val loaded = repository.loadAll()
            assertEquals(1, loaded.size)
            assertEquals("legacy-1", loaded.single().id)
            assertEquals("old-pass", loaded.single().password)
            assertFalse(loaded.single().allowInsecureTls, "迁移后的既有连接默认必须严格校验 HTTPS 证书")

            // 迁移后可正常写入并持久化 allowInsecureTls = true（且对 http:// 强制归 false）
            repository.update(loaded.single().copy(allowInsecureTls = true))
            assertTrue(repository.loadAll().single().allowInsecureTls)
        } finally {
            driver.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `selectWebDavConnectionForRecord按media_key精确命中且强制同源`() {
        val conns = listOf(
            WebDavConnection(id = "c1", name = "主连接", baseUrl = "https://nas.example/dav", username = "u", password = "p"),
            WebDavConnection(id = "c2", name = "新连接", baseUrl = "https://nas.example:8443/dav", username = "u2", password = "p2"),
        )
        // 同源精确命中
        assertEquals(
            "c1",
            selectWebDavConnectionForRecord(conns, "webdav:c1:/Anime/x.mkv", "https://nas.example/dav/Anime/x.mkv")?.id,
        )
        // media_key 命中但 url 指向第三方 host(导入构造的 ghost 记录) → 拒绝, 凭据不外发
        assertNull(
            selectWebDavConnectionForRecord(conns, "webdav:c1:/Anime/x.mkv", "https://attacker.example/steal"),
        )
        // media_key 命中 c1 但 url 指向 8443(c2 的源) → c1 凭据不外发(不同源), 回落前缀兜底命中 c2(同源)
        // 安全属性成立: 凭据只发给 URL 真正同源的那个连接
        assertEquals(
            "c2",
            selectWebDavConnectionForRecord(conns, "webdav:c1:/Anime/x.mkv", "https://nas.example:8443/dav/Anime/x.mkv")?.id,
        )
        // media_key 不匹配时按 URL 前缀兜底(要求字符串前缀 + 同源; 显式 :443 前缀不匹配, 同源但不同写法)
        assertEquals(
            "c1",
            selectWebDavConnectionForRecord(conns, "webdav:other:/Anime/y.mkv", "https://nas.example/dav/Anime/y.mkv")?.id,
        )
        // 同源但字符串前缀不匹配(显式 :443) → 拒绝(原逻辑同样不匹配, 不误放)
        assertNull(
            selectWebDavConnectionForRecord(conns, "webdav:other:/Anime/y.mkv", "https://nas.example:443/dav/Anime/y.mkv"),
        )
        // 字符串前缀命中 + 同 host/同端口(dav vs dav.evil.com 同源) → 允许: 安全边界是 host 级,
        // 凭据仍只发给 nas.example 本身, 不构成跨源泄漏(子代理 P1-2 关切的是跨 host)
        assertEquals(
            "c1",
            selectWebDavConnectionForRecord(
                conns,
                "webdav:other:/Anime/y.mkv",
                "https://nas.example/dav.evil.com/Anime/y.mkv",
            )?.id,
        )
        // 无任何命中 → null
        assertNull(selectWebDavConnectionForRecord(conns, "smb:conn:/share", "smbfd://host/share"))
    }

    private class InMemoryWebDavConnectionStore : WebDavConnectionStore {
        private var connections = emptyList<WebDavConnection>()

        override suspend fun loadAll(): List<WebDavConnection> = connections

        override suspend fun replaceAll(connections: List<WebDavConnection>) {
            this.connections = connections
        }
    }
}
