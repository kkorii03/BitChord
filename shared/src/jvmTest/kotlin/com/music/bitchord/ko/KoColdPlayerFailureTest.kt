package com.music.bitchord.ko

import com.music.bitchord.data.innertube.StreamResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * itx014: the two KoEjsFailureCache tests (a failed EJS solve remembered per
 * player id) went with the cache itself; InnerTubeX 0.14 has no EJS solve to
 * remember. The Creator-first rule is unchanged and stays pinned here.
 */
class KoColdPlayerFailureTest {

    @Test
    fun `Creator leads only an eligible proxy audio walk with no learned winner`() {
        val creator = StreamResolver::creatorFirstManifest
        assertEquals("WEB_CREATOR", creator(true, true, true, null, emptySet()))
        assertNull(creator(false, true, true, null, emptySet()))
        assertNull(creator(true, false, true, null, emptySet()))
        assertNull(creator(true, true, false, null, emptySet()))
        assertNull(creator(true, true, true, "IOS", emptySet()))
        assertNull(creator(true, true, true, null, setOf("WEB_CREATOR__po")))
    }
}
