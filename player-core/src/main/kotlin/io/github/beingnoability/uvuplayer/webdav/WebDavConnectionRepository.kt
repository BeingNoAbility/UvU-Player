package io.github.beingnoability.uvuplayer.webdav

import io.github.beingnoability.uvuplayer.core.security.CredentialCipher
import io.github.beingnoability.uvuplayer.core.security.EncryptedConnectionRepository
import io.github.beingnoability.uvuplayer.core.security.EncryptedConnectionStore
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.playback.DatabaseAccessor
import io.github.beingnoability.uvuplayer.playback.UvuPureDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

interface WebDavConnectionStore {
    suspend fun loadAll(): List<WebDavConnection>
    suspend fun replaceAll(connections: List<WebDavConnection>)
}

class WebDavConnectionRepository(
    store: WebDavConnectionStore,
    credentialCipher: CredentialCipher,
) {
    constructor(database: UvuPureDatabase, credentialCipher: CredentialCipher) :
        this(SqlDelightWebDavConnectionStore(DatabaseAccessor.fixed(database)), credentialCipher)

    internal constructor(databaseAccessor: DatabaseAccessor, credentialCipher: CredentialCipher) :
        this(SqlDelightWebDavConnectionStore(databaseAccessor), credentialCipher)

    private val delegate = EncryptedConnectionRepository(
        store = object : EncryptedConnectionStore<WebDavConnection> {
            override suspend fun loadAll(): List<WebDavConnection> = store.loadAll()
            override suspend fun replaceAll(connections: List<WebDavConnection>) = store.replaceAll(connections)
        },
        credentialCipher = credentialCipher,
        purposePrefix = "webdav",
        idOf = WebDavConnection::id,
        passwordOf = WebDavConnection::password,
        isCredentialUnavailable = WebDavConnection::credentialUnavailable,
        normalize = WebDavConnection::normalized,
        withCredentialState = { item, password, unavailable ->
            item.copy(password = password, credentialUnavailable = unavailable)
        },
    )

    suspend fun loadAll(): List<WebDavConnection> = delegate.loadAll()

    suspend fun playbackHeaders(connectionId: String, playUrl: String): Map<String, String> =
        createClientForPlayback(connectionId, playUrl).playHeaders()

    suspend fun preparePlayback(connectionId: String, playUrl: String): WebDavPlaybackRequest {
        val client = createClientForPlayback(connectionId, playUrl)
        return WebDavPlaybackRequest(
            url = client.resolvePlayUrl(playUrl),
            headers = client.playHeaders(),
            redirectPolicy = io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy.FOLLOW,
        )
    }

    private suspend fun createClientForPlayback(connectionId: String, playUrl: String): WebDavClient {
        val connection = loadAll().firstOrNull { it.id == connectionId }
            ?: error("找不到播放记录对应的 WebDAV 连接")
        check(!connection.credentialUnavailable) { "WebDAV 凭据已失效" }
        check(urlOrigin(playUrl) != null && webDavUrlsHaveSameOrigin(connection.baseUrl, playUrl)) {
            "播放地址与 WebDAV 连接不同源"
        }
        return WebDavClient(
            createHttpClient(),
            connection.baseUrl,
            connection.username,
            connection.password,
        )
    }

    suspend fun save(connections: List<WebDavConnection>, allowCleartext: Boolean = false) {
        delegate.saveAll(connections) { it.validatedForMutation(allowCleartext) }
    }

    suspend fun add(
        conn: WebDavConnection,
        allowCleartext: Boolean = false,
    ): List<WebDavConnection> = delegate.add(
        connection = conn,
        unavailableMessage = "凭据失效的连接不能直接保存",
        validate = { it.validatedForMutation(allowCleartext) },
    )

    suspend fun remove(id: String): List<WebDavConnection> = delegate.remove(id)

    suspend fun update(
        conn: WebDavConnection,
        allowCleartext: Boolean = false,
    ): List<WebDavConnection> = delegate.update(
        connection = conn,
        unavailableMessage = "凭据失效的连接必须重新输入后才能更新",
        validate = { it.validatedForMutation(allowCleartext) },
    )
}

private fun urlOrigin(value: String): String? {
    val trimmed = value.trim()
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) return null
    val authorityStart = schemeEnd + 3
    val authorityEnd = sequenceOf(
        trimmed.indexOf('/', authorityStart),
        trimmed.indexOf('?', authorityStart),
        trimmed.indexOf('#', authorityStart),
    ).filter { it >= 0 }.minOrNull() ?: trimmed.length
    val authority = trimmed.substring(authorityStart, authorityEnd)
    if (authority.isEmpty() || '@' in authority) return null
    return trimmed.substring(0, schemeEnd).lowercase() + "://" + authority.lowercase()
}

private fun WebDavConnection.normalized(): WebDavConnection = copy(
    name = name.trim(),
    baseUrl = baseUrl.trim().trimEnd('/'),
    username = username.trim(),
)

private fun WebDavConnection.validatedForMutation(allowCleartext: Boolean): WebDavConnection {
    val validation = validateWebDavBaseUrl(baseUrl)
    require(validation.isValid) { validation.errorMessage ?: "WebDAV 服务器地址无效" }
    require(!validation.requiresCleartextConfirmation || allowCleartext) {
        "HTTP WebDAV 必须经过用户明确授权"
    }
    return copy(baseUrl = requireNotNull(validation.normalizedUrl)).normalized()
}

private class SqlDelightWebDavConnectionStore(
    private val databaseAccessor: DatabaseAccessor,
) : WebDavConnectionStore {
    override suspend fun loadAll(): List<WebDavConnection> = withContext(Dispatchers.IO) {
        databaseAccessor.withDatabase { database ->
            database.webdavQueries.listAll { id, name, baseUrl, username, password, _ ->
                WebDavConnection(
                    id = id,
                    name = name,
                    baseUrl = baseUrl,
                    username = username,
                    password = password,
                )
            }.executeAsList()
        }
    }

    override suspend fun replaceAll(connections: List<WebDavConnection>) = withContext(Dispatchers.IO) {
        databaseAccessor.withDatabase { database ->
            val queries = database.webdavQueries
            database.transaction {
                queries.deleteAll()
                connections.forEachIndexed { index, connection ->
                    queries.insert(
                        id = connection.id,
                        name = connection.name,
                        base_url = connection.baseUrl,
                        username = connection.username,
                        password = connection.password,
                        sort_order = index.toLong(),
                    )
                }
            }
        }
    }
}

fun selectWebDavConnectionForRecord(
    conns: List<WebDavConnection>,
    mediaKey: String,
    url: String,
): WebDavConnection? {
    val byKey = parseWebDavRecordConnectionId(mediaKey)?.let { key ->
        conns.firstOrNull { it.id == key }
    }
    return when {
        byKey != null && webDavUrlsHaveSameOrigin(byKey.baseUrl, url) -> byKey
        else -> conns.firstOrNull {
            url.startsWith(it.baseUrl.removeSuffix("/")) &&
                webDavUrlsHaveSameOrigin(it.baseUrl, url)
        }
    }
}

fun parseWebDavRecordConnectionId(mediaKey: String): String? {
    if (!mediaKey.startsWith("webdav:")) return null
    val payload = mediaKey.removePrefix("webdav:")
    val separator = payload.indexOf(':')
    if (separator <= 0) return null
    return payload.substring(0, separator)
}

fun parseWebDavRecordPath(mediaKey: String): String? {
    if (!mediaKey.startsWith("webdav:")) return null
    val payload = mediaKey.removePrefix("webdav:")
    val separator = payload.indexOf(':')
    if (separator <= 0 || separator >= payload.lastIndex) return null
    return payload.substring(separator + 1).takeIf { it.isNotBlank() }
}
