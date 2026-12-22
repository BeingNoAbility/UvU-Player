package io.github.beingnoability.uvuplayer.ext.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.InetAddress

const val UVU_PLUGIN_USER_AGENT: String = "UvU-Player/1.0"

fun currentTimeMillis(): Long = System.currentTimeMillis()

suspend fun <T> runSourceCatching(block: suspend () -> T): Result<T> = try {
    currentCoroutineContext().ensureActive()
    val value = block()
    currentCoroutineContext().ensureActive()
    Result.success(value)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    currentCoroutineContext().ensureActive()
    Result.failure(error)
}

interface SourceKeyValueBatch {
    fun putString(key: String, value: String)
    fun remove(key: String)
}

/** 面向纯 JVM 第三方源的最小隔离键值存储（由宿主按 `ext.<extId>:src.<sourceId>:` 命名空间隔离）。 */
interface SourceKeyValueStore {
    suspend fun getString(key: String, default: String? = null): String?
    suspend fun putString(key: String, value: String)
    suspend fun remove(key: String)

    suspend fun edit(block: SourceKeyValueBatch.() -> Unit) {
        val ops = mutableListOf<Pair<String, String?>>()
        val batch = object : SourceKeyValueBatch {
            override fun putString(key: String, value: String) {
                ops += key to value
            }

            override fun remove(key: String) {
                ops += key to null
            }
        }
        block(batch)
        for ((k, v) in ops) {
            if (v == null) remove(k) else putString(k, v)
        }
    }
}

/** 面向纯 JVM 第三方源的最小加密密钥存储（由宿主 Keystore / EncryptedPreferences 隔离托管）。 */
interface SourceSecretStore {
    suspend fun getString(key: String): String?
    suspend fun putString(key: String, value: String)
    suspend fun remove(key: String)
}

class InMemorySourceKeyValueStore : SourceKeyValueStore {
    private val mutex = Mutex()
    private val map = LinkedHashMap<String, String>()

    override suspend fun getString(key: String, default: String?): String? = mutex.withLock {
        map[key] ?: default
    }

    override suspend fun putString(key: String, value: String) {
        mutex.withLock { map[key] = value }
    }

    override suspend fun remove(key: String) {
        mutex.withLock { map.remove(key) }
    }

    override suspend fun edit(block: SourceKeyValueBatch.() -> Unit) {
        mutex.withLock {
            val batch = object : SourceKeyValueBatch {
                override fun putString(key: String, value: String) {
                    map[key] = value
                }

                override fun remove(key: String) {
                    map.remove(key)
                }
            }
            block(batch)
        }
    }

    suspend fun snapshot(): Map<String, String> = mutex.withLock { map.toMap() }
}

class InMemorySourceSecretStore : SourceSecretStore {
    private val mutex = Mutex()
    private val map = LinkedHashMap<String, String>()

    override suspend fun getString(key: String): String? = mutex.withLock { map[key] }

    override suspend fun putString(key: String, value: String) {
        mutex.withLock { map[key] = value }
    }

    override suspend fun remove(key: String) {
        mutex.withLock { map.remove(key) }
    }

    suspend fun snapshot(): Map<String, String> = mutex.withLock { map.toMap() }
}

/** 判断主机名是否为本机回环地址（不触发 DNS 查询）。 */
fun isLoopbackHostLiteral(rawHost: String?): Boolean {
    val host = rawHost?.trim()?.removePrefix("[")?.removeSuffix("]")?.lowercase().orEmpty()
    if (host.isEmpty()) return false
    if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "0:0:0:0:0:0:0:1") return true
    val isNumericLiteral = host.all { it in '0'..'9' || it == '.' } || ':' in host
    if (!isNumericLiteral) return false
    return runCatching { InetAddress.getByName(host).isLoopbackAddress }.getOrDefault(false)
}
