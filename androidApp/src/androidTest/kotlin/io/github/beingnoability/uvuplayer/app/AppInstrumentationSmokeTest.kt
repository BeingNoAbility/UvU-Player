package io.github.beingnoability.uvuplayer.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry
import io.github.beingnoability.uvuplayer.core.platform.AppLanguage
import io.github.beingnoability.uvuplayer.core.platform.wrapAppLocaleContext
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppInstrumentationSmokeTest {

    private val appContext
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @Test
    fun providersAndExtensionsMatchFlavorIsolation() {
        MediaSourceRegistry.discoverAndRegister(appContext.classLoader)
        assertNotNull(MediaSourceRegistry.find("WEBDAV"))
        assertNotNull(MediaSourceRegistry.find("SMB"))
        assertNotNull(MediaSourceRegistry.find("LOCAL"))
        assertNotNull(MediaSourceRegistry.find("EXTERNAL"))

        PlayerExtensionHost.discoverAndRegister(appContext.classLoader)
        val extensions = PlayerExtensionHost.extensions.value
        if (BuildConfig.PURE_PLAYER) {
            assertTrue("pure flavor must load zero extensions", extensions.isEmpty())
        } else {
            assertTrue(
                "full flavor must load danmaku extension via ServiceLoader",
                extensions.any { it.id == "uvu.ext.danmaku" },
            )
            assertTrue(
                "full flavor must load comment extension via ServiceLoader",
                extensions.any { it.id == "uvu.ext.comment" },
            )
            assertEquals(
                listOf("uvu.ext.danmaku", "uvu.ext.comment"),
                extensions.filter { it.id == "uvu.ext.danmaku" || it.id == "uvu.ext.comment" }.map { it.id },
            )
        }
    }

    @Test
    fun bilingualLocaleWrappingSwitchesBetweenEnglishAndChinese() {
        val enCtx = appContext.wrapAppLocaleContext(AppLanguage.EN)
        val zhCtx = appContext.wrapAppLocaleContext(AppLanguage.ZH_CN)
        assertEquals("Play", enCtx.getString(R.string.pip_action_play))
        assertEquals("播放", zhCtx.getString(R.string.pip_action_play))
        assertEquals("Pause", enCtx.getString(R.string.pip_action_pause))
        assertEquals("暂停", zhCtx.getString(R.string.pip_action_pause))
    }

    @Test
    fun fileProviderAuthorityIsRegistered() {
        val authority = "${appContext.packageName}.fileprovider"
        val info = appContext.packageManager.resolveContentProvider(authority, 0)
        assertNotNull("FileProvider authority must be registered in AndroidManifest", info)
    }
}
