package io.github.beingnoability.uvuplayer.core.platform

sealed interface StorageBatchValue {
    data class StringValue(val value: String) : StorageBatchValue
    data class BooleanValue(val value: Boolean) : StorageBatchValue
    data class IntValue(val value: Int) : StorageBatchValue
    data object Removed : StorageBatchValue
}

class StorageBatch {
    private val _changes = LinkedHashMap<String, StorageBatchValue>()
    val changes: Map<String, StorageBatchValue>
        get() = _changes

    fun putString(key: String, value: String) {
        _changes[key] = StorageBatchValue.StringValue(value)
    }

    fun putBoolean(key: String, value: Boolean) {
        _changes[key] = StorageBatchValue.BooleanValue(value)
    }

    fun putInt(key: String, value: Int) {
        _changes[key] = StorageBatchValue.IntValue(value)
    }

    fun remove(key: String) {
        _changes[key] = StorageBatchValue.Removed
    }
}

/** 一次持久化读取产生的不可变快照，避免按字段重复建立平台存储读取流。 */
class StorageSnapshot(values: Map<String, Any?>) {
    private val values = values.toMap()

    fun asMap(): Map<String, Any?> = values

    fun getString(key: String, default: String? = null): String? = values[key] as? String ?: default

    fun getBoolean(key: String, default: Boolean = false): Boolean = when (val value = values[key]) {
        is Boolean -> value
        is String -> value.toBooleanStrictOrNull() ?: default
        else -> default
    }

    fun getInt(key: String, default: Int = 0): Int = when (val value = values[key]) {
        is Int -> value
        is String -> value.toIntOrNull() ?: default
        else -> default
    }
}

/**
 * 持久化抽象。Android 端由 DataStore Preferences 实现，扩展插件经由 [NamespacedStorage] 严格命名空间隔离。
 */
interface Storage {
    /** 平台可提供单次一致快照；轻量实现可返回 null 并沿用逐字段读取。 */
    suspend fun readSnapshot(): StorageSnapshot? = null

    suspend fun getString(key: String, default: String? = null): String?
    suspend fun putString(key: String, value: String)
    suspend fun getBoolean(key: String, default: Boolean = false): Boolean
    suspend fun putBoolean(key: String, value: Boolean)
    suspend fun getInt(key: String, default: Int = 0): Int
    suspend fun putInt(key: String, value: Int)
    suspend fun remove(key: String)

    suspend fun edit(block: StorageBatch.() -> Unit) {
        val batch = StorageBatch().apply(block)
        batch.changes.forEach { (key, value) ->
            when (value) {
                is StorageBatchValue.StringValue -> putString(key, value.value)
                is StorageBatchValue.BooleanValue -> putBoolean(key, value.value)
                is StorageBatchValue.IntValue -> putInt(key, value.value)
                StorageBatchValue.Removed -> remove(key)
            }
        }
    }
}

/**
 * 扩展插件强制命名空间隔离存储装饰器：
 * 所有读写、删除与快照均强制绑定至 [namespacePrefix]（形如 `ext.<pluginId>:`），
 * 防止跨插件与宿主 key 碰撞及意外串读（进程内扩展仍属受信任代码）。
 */
class NamespacedStorage(
    private val delegate: Storage,
    val namespacePrefix: String,
) : Storage {
    init {
        require(namespacePrefix.isNotBlank()) { "namespacePrefix 不能为空" }
    }

    private fun scopedKey(key: String): String {
        require(key.isNotEmpty()) { "Storage key 不能为空" }
        return "$namespacePrefix$key"
    }

    override suspend fun readSnapshot(): StorageSnapshot? {
        val raw = delegate.readSnapshot() ?: return null
        val filtered = LinkedHashMap<String, Any?>()
        raw.asMap().forEach { (k, v) ->
            if (k.startsWith(namespacePrefix) && k.length > namespacePrefix.length) {
                filtered[k.removePrefix(namespacePrefix)] = v
            }
        }
        return StorageSnapshot(filtered)
    }

    override suspend fun getString(key: String, default: String?): String? =
        delegate.getString(scopedKey(key), default)

    override suspend fun putString(key: String, value: String) {
        delegate.putString(scopedKey(key), value)
    }

    override suspend fun getBoolean(key: String, default: Boolean): Boolean =
        delegate.getBoolean(scopedKey(key), default)

    override suspend fun putBoolean(key: String, value: Boolean) {
        delegate.putBoolean(scopedKey(key), value)
    }

    override suspend fun getInt(key: String, default: Int): Int =
        delegate.getInt(scopedKey(key), default)

    override suspend fun putInt(key: String, value: Int) {
        delegate.putInt(scopedKey(key), value)
    }

    override suspend fun remove(key: String) {
        delegate.remove(scopedKey(key))
    }

    override suspend fun edit(block: StorageBatch.() -> Unit) {
        val batch = StorageBatch().apply(block)
        delegate.edit {
            batch.changes.forEach { (key, value) ->
                val scoped = scopedKey(key)
                when (value) {
                    is StorageBatchValue.StringValue -> putString(scoped, value.value)
                    is StorageBatchValue.BooleanValue -> putBoolean(scoped, value.value)
                    is StorageBatchValue.IntValue -> putInt(scoped, value.value)
                    StorageBatchValue.Removed -> remove(scoped)
                }
            }
        }
    }
}
