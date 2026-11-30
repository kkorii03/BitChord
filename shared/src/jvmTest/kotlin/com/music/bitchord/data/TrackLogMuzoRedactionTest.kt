package com.music.bitchord.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * [KO] muzo (11-30): Muzo's key travels as `X-API-Key` on the lookup and as a
 * bearer on every file request. A header map printed by string interpolation
 * (`{Authorization=Bearer …}`) or a header line must never carry it into the
 * log ring, logcat or an exported log.
 */
class TrackLogMuzoRedactionTest {

    @Test
    fun `a printed header map loses its bearer`() {
        val line = redactSensitive("open headers={Authorization=Bearer MARKER123, Range=bytes=0-}")
        assertFalse(line, line.contains("MARKER123"))
        assertEquals("open headers={Authorization=Bearer <redacted>, Range=bytes=0-}", line)
        val last = redactSensitive("headers={Authorization=Bearer MARKER123}")
        assertEquals("headers={Authorization=Bearer <redacted>}", last)
    }

    @Test
    fun `the API key header is redacted in either spelling`() {
        assertEquals("X-API-Key: <redacted>", redactSensitive("X-API-Key: MARKER123"))
        assertEquals("{X-API-Key=<redacted>}", redactSensitive("{X-API-Key=MARKER123}"))
    }

    @Test
    fun `the Muzo log lines themselves are untouched`() {
        listOf(
            "muzo: lookup NnRjwEhFU70 -> 200 remaining=99",
            "muzo: quota spent until 2026-12-01T00:00:00Z",
            "muzo: skipped video row NnRjwEhFU70",
            "muzo: reserve kept remaining=30 for background",
        ).forEach { assertEquals(it, redactSensitive(it)) }
    }
}
