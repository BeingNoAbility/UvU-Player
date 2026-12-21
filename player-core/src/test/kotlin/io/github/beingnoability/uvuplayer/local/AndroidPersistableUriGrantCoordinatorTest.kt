package io.github.beingnoability.uvuplayer.local

import io.github.beingnoability.uvuplayer.core.platform.Storage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AndroidPersistableUriGrantCoordinatorTest {

    @Test
    fun `新增成功只取得一次授权`() = runBlocking {
        val access = FakeAccess()
        val storage = FakeStorage()
        val repo = newRepo(storage, access)

        val list = repo.add("content://media/root")

        assertEquals(1, list.size)
        assertEquals("root", list.single().name)
        assertEquals(1, access.takeCount)
        assertEquals(0, access.releaseCount)
    }

    @Test
    fun `新增写入失败且无其他引用时回滚本次授权`() = runBlocking {
        val access = FakeAccess()
        val storage = FakeStorage(onPutString = { _, _ -> error("存储写入失败") })
        val repo = newRepo(storage, access)

        assertFailsWith<IllegalStateException> {
            repo.add("content://media/root")
        }

        assertEquals(1, access.takeCount)
        assertEquals(1, access.releaseCount)
    }

    @Test
    fun `新增被取消仍在不可取消收尾中回滚本次授权`() = runBlocking {
        val access = FakeAccess()
        val putStarted = CompletableDeferred<Unit>()
        val storage = FakeStorage(
            onPutString = { _, _ ->
                putStarted.complete(Unit)
                awaitCancellation()
            },
        )
        val repo = newRepo(storage, access)
        val job = async {
            repo.add("content://media/root")
        }

        putStarted.await()
        job.cancelAndJoin()

        assertEquals(1, access.takeCount)
        assertEquals(1, access.releaseCount)
    }

    @Test
    fun `已有授权或已有持久化引用时失败不撤销授权`() = runBlocking {
        val existingGrant = FakeAccess(granted = true)
        val failingStorage = FakeStorage(onPutString = { _, _ -> error("写入失败") })
        assertFailsWith<IllegalStateException> {
            newRepo(failingStorage, existingGrant).add("content://media/root")
        }
        assertEquals(0, existingGrant.takeCount)
        assertEquals(0, existingGrant.releaseCount)

        val sharedGrant = FakeAccess()
        val preseededStorage = FakeStorage().apply {
            seed("content://media/root")
            onPutString = { _, _ -> error("写入失败") }
        }
        assertFailsWith<IllegalStateException> {
            newRepo(preseededStorage, sharedGrant).add("content://media/root")
        }
        assertEquals(1, sharedGrant.takeCount)
        assertEquals(0, sharedGrant.releaseCount)
    }

    @Test
    fun `删除最后引用才释放授权且删除失败不释放`() = runBlocking {
        val access = FakeAccess(granted = true)
        val storage = FakeStorage().apply { seed("content://media/root") }
        val repo = newRepo(storage, access)

        storage.onPutString = { _, _ -> error("存储删除失败") }
        assertFailsWith<IllegalStateException> {
            repo.remove("content://media/root")
        }
        assertEquals(0, access.releaseCount)

        storage.onPutString = null
        val after = repo.remove("content://media/root")
        assertTrue(after.isEmpty())
        assertEquals(1, access.releaseCount)
    }

    @Test
    fun `删除已提交但写入后抛取消仍按真实引用释放授权`() = runBlocking {
        val access = FakeAccess(granted = true)
        val storage = FakeStorage().apply { seed("content://media/root") }
        storage.onPutString = { key, value ->
            storage.writeDirect(key, value)
            throw CancellationException("提交完成后调用方取消")
        }
        val repo = newRepo(storage, access)

        assertFailsWith<CancellationException> {
            repo.remove("content://media/root")
        }

        assertTrue(repo.loadAll().isEmpty())
        assertEquals(1, access.releaseCount)
    }

    @Test
    fun `清理阶段无法查询授权时保留授权且不覆盖原始异常`() = runBlocking {
        val access = FakeAccess(granted = true, failGrantQuery = true)
        val storage = FakeStorage(onPutString = { _, _ -> error("原始删除失败") }).apply {
            seed("content://media/root")
        }
        val repo = newRepo(storage, access)

        val error = assertFailsWith<IllegalStateException> {
            repo.remove("content://media/root")
        }

        assertEquals("原始删除失败", error.message)
        assertEquals(0, access.releaseCount)
    }

    @Test
    fun `删除提交后被取消仍完成最后授权释放并传播取消`() = runBlocking {
        val access = FakeAccess(granted = true)
        val checkStarted = CompletableDeferred<Unit>()
        val finishCheck = CompletableDeferred<Unit>()
        val storage = FakeStorage().apply { seed("content://media/root") }
        var reads = 0
        storage.onGetString = {
            reads++
            if (reads == 2) {
                checkStarted.complete(Unit)
                finishCheck.await()
            }
        }
        val repo = newRepo(storage, access)
        val job = async {
            repo.remove("content://media/root")
        }

        checkStarted.await()
        job.cancel()
        finishCheck.complete(Unit)
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(1, access.releaseCount)
    }

    @Test
    fun `并发新增与读取在共享互斥锁下串行化且无重复授权`() = runBlocking {
        val access = FakeAccess()
        val activeOps = AtomicInteger(0)
        val maxActiveOps = AtomicInteger(0)
        val storage = FakeStorage(
            onGetString = {
                val cur = activeOps.incrementAndGet()
                maxActiveOps.accumulateAndGet(cur, ::maxOf)
                delay(1)
                activeOps.decrementAndGet()
            },
            onPutString = { key, value ->
                val cur = activeOps.incrementAndGet()
                maxActiveOps.accumulateAndGet(cur, ::maxOf)
                delay(1)
                activeOps.decrementAndGet()
                key to value
            },
        )
        // Use a dedicated shared mutex across two repository instances to verify lock serialization.
        val sharedMutex = Mutex()
        val repoA = newRepo(storage, access, sharedMutex)
        val repoB = newRepo(storage, access, sharedMutex)

        coroutineScope {
            (0 until 16).map { idx ->
                async(Dispatchers.Default) {
                    if (idx % 2 == 0) repoA.add("content://media/root")
                    else repoB.loadAll()
                }
            }.awaitAll()
        }

        assertEquals(1, access.takeCount)
        assertEquals(1, maxActiveOps.get())
        assertTrue(access.granted)
    }

    private fun newRepo(
        storage: Storage,
        access: PersistableUriGrantAccess,
        mutex: Mutex = Mutex(),
    ): AndroidLocalDirectoryRepository = AndroidLocalDirectoryRepository(
        storage = storage,
        grantAccess = access,
        displayNameResolver = { uri -> uri.substringAfterLast('/') },
        mutationMutex = mutex,
    )

    private class FakeStorage(
        var onGetString: (suspend () -> Unit)? = null,
        var onPutString: (suspend (String, String) -> Any?)? = null,
    ) : Storage {
        private val map = LinkedHashMap<String, Any>()

        fun seed(uri: String) {
            map["local_directories"] = """[{"uri":"$uri","name":"root"}]"""
        }

        fun writeDirect(key: String, value: String) {
            map[key] = value
        }

        override suspend fun getString(key: String, default: String?): String? {
            onGetString?.invoke()
            return map[key] as? String ?: default
        }

        override suspend fun putString(key: String, value: String) {
            val hook = onPutString
            if (hook != null) {
                hook.invoke(key, value)
            }
            map[key] = value
        }

        override suspend fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
        override suspend fun putBoolean(key: String, value: Boolean) {
            map[key] = value
        }

        override suspend fun getInt(key: String, default: Int): Int = map[key] as? Int ?: default
        override suspend fun putInt(key: String, value: Int) {
            map[key] = value
        }

        override suspend fun remove(key: String) {
            map.remove(key)
        }
    }

    private class FakeAccess(
        var granted: Boolean = false,
        private val failGrantQuery: Boolean = false,
    ) : PersistableUriGrantAccess {
        var takeCount = 0
        var releaseCount = 0

        override fun hasReadGrant(uri: String): Boolean {
            if (failGrantQuery) error("无法查询授权")
            return granted
        }

        override fun takeReadGrant(uri: String) {
            takeCount++
            granted = true
        }

        override fun releaseReadGrant(uri: String) {
            releaseCount++
            granted = false
        }
    }
}
