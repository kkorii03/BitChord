package com.music.bitchord.playback

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * up1101 PS-1. StableSessionPlayer reports position through a live supplier,
 * so SimpleBasePlayer cannot see a jump inside the same item (repeat-one wrap,
 * a service-side seek, the Cast re-anchor) and controllers never get
 * onPositionDiscontinuity; PlayerConnection then never counts it in
 * `position.seeks` and the lyrics do not follow. SimpleBasePlayer needs a
 * Looper, so the wiring is pinned on the source like VersionSwapListenWiringTest.
 */
class KoFacadeJumpWiringTest {

    private val facade: String by lazy {
        val root = File(".").canonicalFile
        listOf("app/", "").map { File(root, "${it}src/main/java/com/music/bitchord/playback/StableSessionPlayer.kt") }
            .first { it.exists() }
            .readText()
    }

    private fun body(start: String, end: String) = facade.substringAfter(start).substringBefore(end)

    @Test
    fun `a delegate jump inside the item is relayed as an explicit discontinuity`() {
        val relay = body("private val relay = object : Player.Listener {", "override fun onEvents(")
        assertTrue("the relay listens for the delegate's jumps", relay.contains("override fun onPositionDiscontinuity("))
        assertTrue(relay.contains("pendingJumpReason = reason"))
        val state = body("override fun getState(): State {", "private fun done()")
        assertTrue("the jump is consumed once", state.contains("pendingJumpReason = C.INDEX_UNSET"))
        assertTrue(state.contains("setPositionDiscontinuity(jump, p.currentPosition)"))
    }

    @Test
    fun `facade seeks and item changes are not reported twice`() {
        val relay = body("private val relay = object : Player.Listener {", "override fun onEvents(")
        assertTrue(relay.contains("if (inFacadeSeek) return"))
        assertTrue(relay.contains("oldPosition.mediaItemIndex != newPosition.mediaItemIndex"))
        assertTrue("a forward re-anchor stays a non-jump",
            relay.contains("newPosition.positionMs > oldPosition.positionMs"))
        val seek = body("override fun handleSeek(", "class QueueOrderTimeline")
        assertTrue(seek.indexOf("inFacadeSeek = true") in 0 until seek.indexOf("d.seekToNext()"))
        assertTrue(seek.contains("finally {") && seek.contains("inFacadeSeek = false"))
    }
}
