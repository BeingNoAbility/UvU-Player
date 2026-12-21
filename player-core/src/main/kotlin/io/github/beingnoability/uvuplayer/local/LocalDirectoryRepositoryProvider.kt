package io.github.beingnoability.uvuplayer.local

import android.content.Context
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider

object LocalDirectoryRepositoryProvider {
    @Volatile
    private var instance: LocalDirectoryRepository? = null

    fun get(context: Context): LocalDirectoryRepository =
        instance ?: synchronized(this) {
            instance ?: AndroidLocalDirectoryRepository(
                storage = SettingsRepositoryProvider.storage(context.applicationContext),
                context = context.applicationContext,
            ).also { instance = it }
        }
}
