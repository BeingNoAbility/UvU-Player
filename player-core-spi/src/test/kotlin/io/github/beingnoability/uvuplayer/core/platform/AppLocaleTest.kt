package io.github.beingnoability.uvuplayer.core.platform

import kotlin.test.Test
import kotlin.test.assertEquals

class AppLocaleTest {

    @Test
    fun `AppLanguage fromStored handles tags, enum names, regional variants and blanks`() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromStored(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromStored(""))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromStored("SYSTEM"))
        assertEquals(AppLanguage.ZH_CN, AppLanguage.fromStored("zh-CN"))
        assertEquals(AppLanguage.ZH_CN, AppLanguage.fromStored("ZH_CN"))
        assertEquals(AppLanguage.ZH_CN, AppLanguage.fromStored("zh-Hans-CN"))
        assertEquals(AppLanguage.ZH_CN, AppLanguage.fromStored("zh-SG"))
        assertEquals(AppLanguage.EN, AppLanguage.fromStored("en"))
        assertEquals(AppLanguage.EN, AppLanguage.fromStored("en-US"))
        assertEquals(AppLanguage.EN, AppLanguage.fromStored("EN"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromStored("fr-FR"))
    }

    @Test
    fun `resolveEffectiveLocale maps ZH_CN and EN accurately`() {
        val zh = AppLocaleStore.resolveEffectiveLocale(AppLanguage.ZH_CN)
        assertEquals("zh", zh.language)
        assertEquals("CN", zh.country)

        val en = AppLocaleStore.resolveEffectiveLocale(AppLanguage.EN)
        assertEquals("en", en.language)
    }
}
