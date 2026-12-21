package io.github.beingnoability.uvuplayer.smb

import android.content.Context
import io.github.beingnoability.uvuplayer.core.security.AndroidCredentialCipher
import io.github.beingnoability.uvuplayer.playback.DatabaseAccessor
import io.github.beingnoability.uvuplayer.playback.UvuDatabaseProvider

/** SMB 连接仓库进程级单例，与首页和 PlayerActivity 共用同一把读改写锁。 */
object SmbConnectionRepositoryProvider {
    @Volatile private var instance: SmbConnectionRepository? = null

    fun get(context: Context): SmbConnectionRepository = instance ?: synchronized(this) {
        val appContext = context.applicationContext
        instance ?: SmbConnectionRepository(
            UvuDatabaseProvider.accessor(appContext),
            AndroidCredentialCipher(),
        ).also { instance = it }
    }
}
