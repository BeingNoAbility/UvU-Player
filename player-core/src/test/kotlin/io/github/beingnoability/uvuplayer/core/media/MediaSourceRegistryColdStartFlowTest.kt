package io.github.beingnoability.uvuplayer.core.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MediaSourceRegistryColdStartFlowTest {

    @Test
    fun `cold MediaSourceRegistryStore providers StateFlow immediately exposes defaults on first access`() {
        val store = MediaSourceRegistryStore()
        // Do NOT call allProviders() or find() first — simulate MediaSourceScreen / SettingsScreen collecting providers on cold start
        val coldProviders = store.providers.value
        assertEquals(listOf("WEBDAV", "SMB", "LOCAL", "EXTERNAL"), coldProviders.map { it.providerId })
        assertTrue(coldProviders.any { it.addChoices.isNotEmpty() })
        assertTrue(coldProviders.any { !it.settingsCategoryTitle.isNullOrBlank() })
    }
}
