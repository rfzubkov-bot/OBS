package com.wdtt.client.lite

import com.wdtt.client.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Test

/** Masking: voice + video by default (it falls back to the audio stream on an older server). */
class ObfsModeTest {
    @Test fun voiceAndVideoByDefault() {
        assertEquals("unified", SettingsStore.normalizeObfsMode(null))
        assertEquals("unified", SettingsStore.normalizeObfsMode(""))
        assertEquals("unified", SettingsStore.normalizeObfsMode("unified"))
        assertEquals("unified", SettingsStore.normalizeObfsMode("something"))
    }

    @Test fun anExplicitChoiceStays() {
        assertEquals("audio", SettingsStore.normalizeObfsMode("audio"))
        assertEquals("video", SettingsStore.normalizeObfsMode("VIDEO"))
        assertEquals("unified", SettingsStore.normalizeObfsMode("mix"))
    }

    @Test fun journalNamesTheMode() {
        assertEquals("Голос + видео (OPUS + H.264)", SettingsStore.obfsModeDisplay(""))
        assertEquals("Аудиозвонок (OPUS)", SettingsStore.obfsModeDisplay("audio"))
    }
}
