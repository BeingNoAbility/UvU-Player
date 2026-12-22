package io.github.beingnoability.uvuplayer.smb

import io.github.beingnoability.uvuplayer.core.security.CredentialCipher
import io.github.beingnoability.uvuplayer.core.security.EncryptedConnectionRepository
import io.github.beingnoability.uvuplayer.core.security.EncryptedConnectionStore
import io.github.beingnoability.uvuplayer.domain.SmbConnection
import io.github.beingnoability.uvuplayer.playback.DatabaseAccessor
import io.github.beingnoability.uvuplayer.playback.UvuPureDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

interface SmbConnectionStore {
    suspend fun loadAll(): List<SmbConnection>
    suspend fun replaceAll(connections: List<SmbConnection>)
}

class SmbConnectionRepository(
    store: SmbConnectionStore,
    credentialCipher: CredentialCipher,
) {
    constructor(database: UvuPureDatabase, credentialCipher: CredentialCipher) :
        this(SqlDelightSmbConnectionStore(DatabaseAccessor.fixed(database)), credentialCipher)

    internal constructor(databaseAccessor: DatabaseAccessor, credentialCipher: CredentialCipher) :
        this(SqlDelightSmbConnectionStore(databaseAccessor), credentialCipher)

    private val delegate = EncryptedConnectionRepository(
        store = object : EncryptedConnectionStore<SmbConnection> {
            override suspend fun loadAll(): List<SmbConnection> = store.loadAll()
            override suspend fun replaceAll(connections: List<SmbConnection>) = store.replaceAll(connections)
        },
        credentialCipher = credentialCipher,
        purposePrefix = "smb",
        idOf = SmbConnection::id,
        passwordOf = SmbConnection::password,
        isCredentialUnavailable = SmbConnection::credentialUnavailable,
        normalize = SmbConnection::normalized,
        withCredentialState = { item, password, unavailable ->
            item.copy(password = password, credentialUnavailable = unavailable)
        },
    )

    suspend fun loadAll(): List<SmbConnection> = delegate.loadAll()

    suspend fun add(connection: SmbConnection): List<SmbConnection> = delegate.add(
        connection = connection,
        unavailableMessage = "SMB connection with unavailable credentials cannot be saved directly",
        validate = SmbConnection::validated,
    )

    suspend fun update(connection: SmbConnection): List<SmbConnection> = delegate.update(
        connection = connection,
        unavailableMessage = "SMB connection with unavailable credentials requires re-entering the password",
        validate = SmbConnection::validated,
    )

    suspend fun remove(id: String): List<SmbConnection> = delegate.remove(id)
}

private fun SmbConnection.normalized(): SmbConnection = copy(
    name = name.trim(),
    host = host.trim(),
    share = share.trim().trim('/').replace('/', '\\'),
    username = username.trim(),
    domain = domain.trim(),
    port = port,
)

private fun SmbConnection.validated(): SmbConnection {
    val normalized = normalized()
    require(normalized.id.isNotBlank()) { "SMB connection ID cannot be blank" }
    require(normalized.name.isNotBlank()) { "SMB connection name cannot be blank" }
    require(normalized.host.isNotBlank() && normalized.host.none { it.isWhitespace() || it in "/\\@" }) {
        "Invalid SMB host address"
    }
    require(normalized.port in 1..65535) { "Invalid SMB port" }
    require(normalized.share.isNotBlank() && normalized.share.none { it in "\\/:?*\"<>|" }) {
        "Invalid SMB share name"
    }
    return normalized
}

private class SqlDelightSmbConnectionStore(
    private val databaseAccessor: DatabaseAccessor,
) : SmbConnectionStore {
    override suspend fun loadAll(): List<SmbConnection> = withContext(Dispatchers.IO) {
        databaseAccessor.withDatabase { database ->
            database.smbQueries.listAll { id, name, host, port, shareName, username, password, domain, requireEncryption, _ ->
                SmbConnection(
                    id = id,
                    name = name,
                    host = host,
                    port = port.toInt(),
                    share = shareName,
                    username = username,
                    password = password,
                    domain = domain,
                    requireEncryption = requireEncryption != 0L,
                )
            }.executeAsList()
        }
    }

    override suspend fun replaceAll(connections: List<SmbConnection>) = withContext(Dispatchers.IO) {
        databaseAccessor.withDatabase { database ->
            val queries = database.smbQueries
            database.transaction {
                queries.deleteAll()
                connections.forEachIndexed { index, connection ->
                    queries.insert(
                        id = connection.id,
                        name = connection.name,
                        host = connection.host,
                        port = connection.port.toLong(),
                        share_name = connection.share,
                        username = connection.username,
                        password = connection.password,
                        domain = connection.domain,
                        require_encryption = if (connection.requireEncryption) 1L else 0L,
                        sort_order = index.toLong(),
                    )
                }
            }
        }
    }
}
