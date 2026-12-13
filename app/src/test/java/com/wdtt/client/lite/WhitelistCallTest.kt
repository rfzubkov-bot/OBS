package com.wdtt.client.lite

import android.media.AudioManager
import com.wdtt.client.WhitelistProbe
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2.2.11: во время телефонного звонка проверка белых списков не идёт (ложные белые списки). */
class WhitelistCallTest {
    @Test fun normalModeProbes() {
        assertFalse(WhitelistProbe.callBlocksProbe(AudioManager.MODE_NORMAL, dataSuspended = false))
    }

    @Test fun messengerCallDoesNotBlock() {
        // VoIP (Telegram, VK) мобильные данные не останавливает.
        assertFalse(WhitelistProbe.callBlocksProbe(AudioManager.MODE_IN_COMMUNICATION, dataSuspended = false))
    }

    @Test fun phoneCallBlocks() {
        assertTrue(WhitelistProbe.callBlocksProbe(AudioManager.MODE_IN_CALL, dataSuspended = false))
        assertTrue(WhitelistProbe.callBlocksProbe(AudioManager.MODE_RINGTONE, dataSuspended = false))
        assertTrue(WhitelistProbe.callBlocksProbe(AudioManager.MODE_CALL_SCREENING, dataSuspended = false))
    }

    @Test fun suspendedDataBlocks() {
        assertTrue(WhitelistProbe.callBlocksProbe(AudioManager.MODE_NORMAL, dataSuspended = true))
    }
}
