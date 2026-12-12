package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CountryFlagTest {
    @Test fun englishName() = assertEquals("FI", CountryFlag.code("OBS · Finland"))
    @Test fun russianName() = assertEquals("NL", CountryFlag.code("Нидерланды"))
    @Test fun russianCase() = assertEquals("DE", CountryFlag.code("Сервер в Германии"))
    @Test fun city() = assertEquals("RU", CountryFlag.code("Москва 2"))
    @Test fun codeToken() = assertEquals("GB", CountryFlag.code("OBS UK-1"))
    @Test fun codeInsideWordIgnored() = assertNull(CountryFlag.code("Defender"))
    @Test fun unknown() = assertNull(CountryFlag.code("Мой сервер"))
    @Test fun emoji() = assertEquals("🇫🇮", CountryFlag.emoji("FI"))
    @Test fun withFlag() = assertEquals("🇫🇮 OBS · Finland", CountryFlag.withFlag("OBS · Finland"))
    @Test fun keepsExistingFlag() = assertEquals("🇩🇪 Berlin", CountryFlag.withFlag("🇩🇪 Berlin"))
}
