package com.kerneldroid.karchiver.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppLanguageTest {

    @Test
    fun fromIdMatchesKnownIdsAndFallsBackToSystem() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromId("system"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromId("en"))
        assertEquals(AppLanguage.RUSSIAN, AppLanguage.fromId("ru"))
        assertEquals(AppLanguage.CHINESE, AppLanguage.fromId("zh"))

        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromId(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromId(""))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromId("de"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromId("EN"))
    }

    @Test
    fun fromTagMatchesLanguageComponentAcrossRegionalVariants() {
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromTag("en"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromTag("en-US"))
        assertEquals(AppLanguage.RUSSIAN, AppLanguage.fromTag("ru-RU"))
        assertEquals(AppLanguage.CHINESE, AppLanguage.fromTag("zh-CN"))
        assertEquals(AppLanguage.CHINESE, AppLanguage.fromTag("zh-TW"))
        assertEquals(AppLanguage.CHINESE, AppLanguage.fromTag("zh-Hans-CN"))

        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag(""))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag("fr-FR"))
    }

    @Test
    fun localePropertyReflectsTagAndIsNullForSystem() {
        assertNull(AppLanguage.SYSTEM.locale)
        assertEquals("en", AppLanguage.ENGLISH.locale?.language)
        assertEquals("ru", AppLanguage.RUSSIAN.locale?.language)
        assertEquals("zh", AppLanguage.CHINESE.locale?.language)
        assertEquals("CN", AppLanguage.CHINESE.locale?.country)
    }
}
