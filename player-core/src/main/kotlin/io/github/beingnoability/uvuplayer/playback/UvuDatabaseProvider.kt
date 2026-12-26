package io.github.beingnoability.uvuplayer.playback

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock

internal const val PURE_DATABASE_FILENAME = "uvu_v1.db"
private const val DB_COPY_BUFFER_BYTES = 64 * 1024

internal interface DatabaseAccessor {
    fun <T> withDatabase(block: (UvuPureDatabase) -> T): T

    companion object {
        fun fixed(database: UvuPureDatabase): DatabaseAccessor = object : DatabaseAccessor {
            override fun <T> withDatabase(block: (UvuPureDatabase) -> T): T = block(database)
        }
    }
}

/**
 * 基于 ReentrantReadWriteLock 的活句柄切换控制器：
 * - 普通查询/事务持 readLock 并发执行（匹配 SQLite WAL），保证切换期间不会读写已关闭驱动；
 * - 首次懒打开持 writeLock 后原子降级为 readLock，杜绝检查-打开间隙；
 * - switchLocation 全程持 writeLock（含 !fromFile.exists() 分支），排空全部在途读写后关闭旧驱动、
 *   迁移校验、重开新库并递增 databaseVersion。
 */
internal class ManagedDatabaseSwitchController {
    private val rwLock = ReentrantReadWriteLock()
    @Volatile private var instance: UvuPureDatabase? = null
    @Volatile private var activeDriver: SqlDriver? = null
    private val mutableDatabaseVersion = MutableStateFlow(0L)
    val databaseVersion: StateFlow<Long> = mutableDatabaseVersion.asStateFlow()

    fun <T> withDatabase(
        openDatabase: () -> Pair<SqlDriver, UvuPureDatabase>,
        block: (UvuPureDatabase) -> T,
    ): T {
        val readLock = rwLock.readLock()
        readLock.lock()
        val fast = instance
        if (fast != null) {
            return try {
                block(fast)
            } finally {
                readLock.unlock()
            }
        }
        readLock.unlock()

        val writeLock = rwLock.writeLock()
        writeLock.lock()
        val opened = try {
            instance ?: openDatabase().let { (driver, db) ->
                activeDriver = driver
                instance = db
                db
            }
        } catch (error: Throwable) {
            writeLock.unlock()
            throw error
        }
        // writeLock -> readLock 原子降级，确保当前调用者在释放写锁前始终持有效读锁
        readLock.lock()
        writeLock.unlock()
        return try {
            block(opened)
        } finally {
            readLock.unlock()
        }
    }

    fun getOrOpen(openDatabase: () -> Pair<SqlDriver, UvuPureDatabase>): UvuPureDatabase =
        withDatabase(openDatabase) { it }

    fun switchLocation(
        currentLocation: () -> String,
        targetLocation: String,
        databaseFileFor: (String) -> File,
        verifyFile: (File) -> Unit,
        commitLocation: (String) -> Boolean,
        openDatabase: () -> Pair<SqlDriver, UvuPureDatabase>,
        checkpointFile: (File) -> Unit = {},
        onSwitched: () -> Unit = {},
    ): Boolean {
        val writeLock = rwLock.writeLock()
        writeLock.lock()
        val switched = try {
            val current = currentLocation()
            if (current == targetLocation) return true

            val fromFile = databaseFileFor(current)
            val toFile = databaseFileFor(targetLocation)
            if (!fromFile.exists()) {
                runCatching { activeDriver?.close() }
                activeDriver = null
                instance = null
                val committed = commitLocation(targetLocation)
                val (driver, db) = openDatabase()
                activeDriver = driver
                instance = db
                if (committed) {
                    mutableDatabaseVersion.update { it + 1L }
                }
                committed
            } else {
                val migrated = migrateDatabaseFiles(
                    fromFile = fromFile,
                    toFile = toFile,
                    beforeCopy = {
                        runCatching { activeDriver?.close() }
                        activeDriver = null
                        instance = null
                        checkpointFile(fromFile)
                    },
                    verify = verifyFile,
                    commitLocation = { commitLocation(targetLocation) },
                )
                val (driver, db) = openDatabase()
                activeDriver = driver
                instance = db
                if (migrated) {
                    mutableDatabaseVersion.update { it + 1L }
                }
                migrated
            }
        } finally {
            writeLock.unlock()
        }
        if (switched) {
            runCatching { onSwitched() }
        }
        return switched
    }

    fun closeForTest() {
        val writeLock = rwLock.writeLock()
        writeLock.lock()
        try {
            runCatching { activeDriver?.close() }
            activeDriver = null
            instance = null
        } finally {
            writeLock.unlock()
        }
    }
}

object UvuDatabaseProvider {
    private val controller = ManagedDatabaseSwitchController()
    val databaseVersion: StateFlow<Long> = controller.databaseVersion

    fun <T> withDatabase(context: Context, block: (UvuPureDatabase) -> T): T {
        val appContext = context.applicationContext
        return controller.withDatabase(
            openDatabase = { openDatabaseDriverAndInstance(appContext) },
            block = block,
        )
    }

    internal fun accessor(context: Context): DatabaseAccessor {
        val appContext = context.applicationContext
        return object : DatabaseAccessor {
            override fun <T> withDatabase(block: (UvuPureDatabase) -> T): T =
                this@UvuDatabaseProvider.withDatabase(appContext, block)
        }
    }

    fun get(context: Context): UvuPureDatabase {
        val appContext = context.applicationContext
        return controller.getOrOpen { openDatabaseDriverAndInstance(appContext) }
    }

    fun currentLocation(context: Context): String = DatabaseLocationStore.get(context.applicationContext)

    fun databaseFile(context: Context, location: String = currentLocation(context)): File {
        val appContext = context.applicationContext
        return if (location == DatabaseLocationStore.EXTERNAL) {
            val base = appContext.getExternalFilesDir(null) ?: appContext.filesDir
            File(File(base, "databases"), PURE_DATABASE_FILENAME)
        } else {
            appContext.getDatabasePath(PURE_DATABASE_FILENAME)
        }
    }

    suspend fun switchLocation(context: Context, targetLocation: String): Boolean =
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            val normalized = if (targetLocation == DatabaseLocationStore.EXTERNAL) {
                DatabaseLocationStore.EXTERNAL
            } else {
                DatabaseLocationStore.INTERNAL
            }
            controller.switchLocation(
                currentLocation = { DatabaseLocationStore.get(appContext) },
                targetLocation = normalized,
                databaseFileFor = { loc -> databaseFile(appContext, loc) },
                verifyFile = { file ->
                    SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                        check(db.isDatabaseIntegrityOk) { "Database integrity check failed" }
                    }
                },
                commitLocation = { loc -> DatabaseLocationStore.set(appContext, loc) },
                openDatabase = { openDatabaseDriverAndInstance(appContext) },
                checkpointFile = ::checkpointWalBeforeMigration,
                onSwitched = {
                    PlaybackRecordRepositoryImpl.notifyDatabaseSwitched()
                    PinnedFolderRepositoryImpl.notifyDatabaseSwitched()
                    FolderPlaybackPrefsRepositoryImpl.notifyDatabaseSwitched()
                },
            )
        }

    /**
     * 迁移前必须对启用了 WAL 的源库执行 `PRAGMA wal_checkpoint(TRUNCATE)`，确认 `busy == 0`
     * 且 `-wal` 为空后再拷贝主库，杜绝未合并 WAL 脏页在迁移删旧库后永久丢失。
     */
    private fun checkpointWalBeforeMigration(dbFile: File) {
        val walFile = File(dbFile.parentFile, "${dbFile.name}-wal")
        if (!walFile.exists() || walFile.length() == 0L) return
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor ->
                check(cursor.moveToFirst()) { "PRAGMA wal_checkpoint(TRUNCATE) returned no row" }
                val busy = cursor.getInt(0)
                check(busy == 0) {
                    "SQLite WAL checkpoint busy=$busy; aborting migration to protect uncommitted pages"
                }
            }
        }
        check(!walFile.exists() || walFile.length() == 0L) {
            "SQLite WAL file still non-empty (${walFile.length()} bytes) after TRUNCATE checkpoint"
        }
    }

    private fun openDatabaseDriverAndInstance(appContext: Context): Pair<SqlDriver, UvuPureDatabase> {
        val location = DatabaseLocationStore.get(appContext)
        val dbFile = databaseFile(appContext, location)
        dbFile.parentFile?.mkdirs()

        val driver = AndroidSqliteDriver(
            schema = UvuPureDatabase.Schema,
            context = appContext,
            name = dbFile.absolutePath,
            callback = object : AndroidSqliteDriver.Callback(UvuPureDatabase.Schema) {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    db.enableWriteAheadLogging()
                    db.setForeignKeyConstraintsEnabled(true)
                }
            },
        )
        return driver to UvuPureDatabase(driver)
    }
}

/**
 * 原子迁移 SQLite 数据库文件（保留兼容原 DatabaseFileMigrationTest 契约）：
 * 先复制到 .part 临时文件 -> 清理目标旧 wal/shm -> verify 完整性 -> 原子重命名 -> commitLocation 提交后才删旧库。
 */
internal fun migrateDatabaseFiles(
    fromFile: File,
    toFile: File,
    beforeCopy: () -> Unit,
    verify: (File) -> Unit,
    commitLocation: () -> Boolean,
): Boolean {
    if (!fromFile.exists()) return false
    val parent = toFile.parentFile ?: return false
    if (!parent.exists() && !parent.mkdirs()) return false
    val partFile = File(parent, "${toFile.name}.part")

    return try {
        // beforeCopy（含 WAL TRUNCATE checkpoint）若失败必须中止迁移，严禁拷贝未合并主库并删原 -wal
        beforeCopy()
        partFile.delete()
        fromFile.inputStream().use { input ->
            partFile.outputStream().use { output ->
                val buf = ByteArray(DB_COPY_BUFFER_BYTES)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                }
                output.fd.sync()
            }
        }
        verify(partFile)
        deleteSidecarFiles(toFile)
        if (toFile.exists()) toFile.delete()
        check(partFile.renameTo(toFile)) { "Failed to rename database file" }
        val committed = commitLocation()
        if (!committed) return false
        deleteSidecarFiles(fromFile)
        fromFile.delete()
        true
    } catch (_: Throwable) {
        partFile.delete()
        false
    }
}

private fun deleteSidecarFiles(dbFile: File) {
    File(dbFile.parentFile, "${dbFile.name}-wal").delete()
    File(dbFile.parentFile, "${dbFile.name}-shm").delete()
    File(dbFile.parentFile, "${dbFile.name}-journal").delete()
}
