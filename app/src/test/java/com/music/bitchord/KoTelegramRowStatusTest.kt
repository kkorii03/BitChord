package com.music.bitchord

import com.music.bitchord.ko.koTelegramRowConnected
import com.music.bitchord.telegram.TelegramAuthStage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 12-01 phone tour: signed in to Telegram, the Account page still offered
 * "tap to connect", because the client rests CLOSED between searches and the
 * row only trusted a live READY.
 */
class KoTelegramRowStatusTest {

    @Test
    fun `a validated login resting closed reads connected`() {
        assertTrue(koTelegramRowConnected(TelegramAuthStage.CLOSED, validated = true))
        assertTrue(koTelegramRowConnected(TelegramAuthStage.STARTING, validated = true))
        assertTrue(koTelegramRowConnected(TelegramAuthStage.READY, validated = false))
    }

    @Test
    fun `a login step or no login reads tap to connect`() {
        assertFalse(koTelegramRowConnected(TelegramAuthStage.WAIT_PHONE, validated = true))
        assertFalse(koTelegramRowConnected(TelegramAuthStage.WAIT_CODE, validated = true))
        assertFalse(koTelegramRowConnected(TelegramAuthStage.UNSUPPORTED, validated = true))
        assertFalse(koTelegramRowConnected(TelegramAuthStage.CLOSED, validated = false))
    }
}
