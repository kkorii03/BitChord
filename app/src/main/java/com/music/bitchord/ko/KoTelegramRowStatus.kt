package com.music.bitchord.ko

import com.music.bitchord.telegram.TelegramAuthStage

/**
 * Whether the Account page's Telegram row reads "connected".
 *
 * A signed-in session rests CLOSED between searches (only the Telegram page
 * and a search open TDLib), so the live stage alone said "tap to connect" for
 * a working login. The persisted Ready marker covers that rest; a stage that
 * is asking for a login step, or a device TDLib cannot run on, still wins.
 */
internal fun koTelegramRowConnected(stage: TelegramAuthStage, validated: Boolean): Boolean =
    stage == TelegramAuthStage.READY || (validated && stage !in TELEGRAM_LOGIN_STAGES)

private val TELEGRAM_LOGIN_STAGES = setOf(
    TelegramAuthStage.WAIT_CREDENTIALS,
    TelegramAuthStage.WAIT_PHONE,
    TelegramAuthStage.WAIT_CODE,
    TelegramAuthStage.WAIT_PASSWORD,
    TelegramAuthStage.UNSUPPORTED,
)
