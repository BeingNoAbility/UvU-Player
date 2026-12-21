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

interface PluginKeyValueStorage {
    suspend fun getString(key: String, default: String? = null): String?
    suspend fun putString(key: String, value: String)
    suspend fun remove(key: String)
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
}
