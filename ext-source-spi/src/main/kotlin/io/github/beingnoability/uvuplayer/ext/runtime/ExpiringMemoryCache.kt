package io.github.beingnoability.uvuplayer.ext.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 线程安全、支持单飞并发合并（in-flight deduplication）与权重上限淘汰的内存缓存，
 * 供各评论/弹幕源与宿主通用图片管道共享。
 */
public class ExpiringMemoryCache<K : Any, V : Any>(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val nowMillis: () -> Long = ::currentTimeMillis,
    private val maxWeight: Long = Long.MAX_VALUE,
    private val weightOf: (V) -> Long = { 1L },
) {
    private data class Entry<V>(val value: V, val expiresAt: Long, val accessOrder: Long, val weight: Long)
    private data class Pending<V>(
        val deferred: CompletableDeferred<V>,
        val generation: Long,
        val leaderJob: Job?,
    )

    private val mutex = Mutex()
    private val entries = mutableMapOf<K, Entry<V>>()
    private val inFlight = mutableMapOf<K, Pending<V>>()
    private var accessCounter = 0L
    private var generation = 0L
    private var totalWeight = 0L

    init {
        require(ttlMillis > 0)
        require(maxEntries > 0)
        require(maxWeight > 0)
    }

    public suspend fun getOrLoad(key: K, refresh: Boolean = false, loader: suspend () -> V): V {
        while (true) {
            var leader = false
            val callerJob = currentCoroutineContext()[Job]
            val pending = mutex.withLock {
                val now = nowMillis()
                entries.filterValues { it.expiresAt <= now }.keys.toList().forEach(::removeEntry)
                if (refresh) removeEntry(key)
                entries[key]?.let { cached ->
                    entries[key] = cached.copy(accessOrder = ++accessCounter)
                    return cached.value
                }
                inFlight[key] ?: Pending(CompletableDeferred<V>(), generation, callerJob).also {
                    inFlight[key] = it
                    leader = true
                }
            }
            if (!leader) {
                try {
                    return pending.deferred.await()
                } catch (_: LeaderJobCancelledForRetryException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }

            return try {
                val value = loader()
                mutex.withLock {
                    if (pending.generation == generation && inFlight[key] === pending) {
                        val weight = weightOf(value).coerceAtLeast(0L)
                        if (weight <= maxWeight) {
                            while (
                                entries.size >= maxEntries ||
                                totalWeight > maxWeight - weight
                            ) {
                                val oldest = entries.minByOrNull { it.value.accessOrder }?.key ?: break
                                removeEntry(oldest)
                            }
                            entries[key] = Entry(value, nowMillis() + ttlMillis, ++accessCounter, weight)
                            totalWeight += weight
                        }
                        inFlight.remove(key)
                        pending.deferred.complete(value)
                    }
                }
                value
            } catch (cancelled: CancellationException) {
                failInFlight(key, pending, cancelled)
                throw cancelled
            } catch (throwable: Throwable) {
                failInFlight(key, pending, throwable)
                throw throwable
            }
        }
    }

    private suspend fun failInFlight(key: K, pending: Pending<V>, throwable: Throwable) {
        val leaderJobCancelled = currentCoroutineContext()[Job]?.isCancelled == true
        withContext(NonCancellable) {
            mutex.withLock {
                if (inFlight[key] === pending) {
                    inFlight.remove(key)
                    pending.deferred.completeExceptionally(
                        if (leaderJobCancelled) LeaderJobCancelledForRetryException() else throwable,
                    )
                }
            }
        }
    }

    public suspend fun invalidate(key: K) {
        mutex.withLock { removeEntry(key) }
    }

    public suspend fun contains(key: K): Boolean = mutex.withLock {
        val entry = entries[key] ?: return@withLock false
        if (entry.expiresAt <= nowMillis()) {
            removeEntry(key)
            false
        } else {
            entries[key] = entry.copy(accessOrder = ++accessCounter)
            true
        }
    }

    public suspend fun clear() {
        val clearJob = currentCoroutineContext()[Job]
        val pending = mutex.withLock {
            generation++
            entries.clear()
            totalWeight = 0L
            inFlight.values.toList().also { inFlight.clear() }
        }
        pending.forEach {
            it.deferred.cancel()
            if (it.leaderJob !== clearJob) it.leaderJob?.cancel()
        }
    }

    public suspend fun size(): Int = mutex.withLock { entries.size }

    private fun removeEntry(key: K) {
        entries.remove(key)?.let { totalWeight -= it.weight }
    }

    public companion object {
        public const val DEFAULT_TTL_MILLIS: Long = 5 * 60 * 1_000L
        public const val DEFAULT_MAX_ENTRIES: Int = 64
    }
}

private class LeaderJobCancelledForRetryException : Exception()
