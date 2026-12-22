package io.github.beingnoability.uvuplayer.plugin.internal

import com.google.re2j.Pattern
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class PluginSafeRegex(pattern: String, ignoreCase: Boolean = false) {
    private val delegate = Pattern.compile(pattern, if (ignoreCase) Pattern.CASE_INSENSITIVE else 0)

    fun find(input: String): PluginRegexMatch? {
        val matcher = delegate.matcher(input)
        if (!matcher.find()) return null
        return PluginRegexMatch(
            groupValues = (0..matcher.groupCount()).map { index -> matcher.group(index).orEmpty() },
        )
    }
}

internal data class PluginRegexMatch(
    val groupValues: List<String>,
)

internal fun pluginTimeMillis(): Long = System.currentTimeMillis()

suspend fun <T> runPluginCatching(block: suspend () -> T): Result<T> = try {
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

interface PluginKeyValueBatch {
    fun putString(key: String, value: String)
    fun remove(key: String)
}

interface PluginKeyValueStorage {
    suspend fun getString(key: String, default: String? = null): String?
    suspend fun putString(key: String, value: String)
    suspend fun remove(key: String)

    /** 原子批量写入：支持底层存储将多键变更合并为单次落盘。 */
    suspend fun edit(block: PluginKeyValueBatch.() -> Unit) {
        val ops = mutableListOf<Pair<String, String?>>()
        val batch = object : PluginKeyValueBatch {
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

class InMemoryPluginKeyValueStorage : PluginKeyValueStorage {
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

    override suspend fun edit(block: PluginKeyValueBatch.() -> Unit) {
        mutex.withLock {
            val batch = object : PluginKeyValueBatch {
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
}
