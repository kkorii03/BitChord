package com.music.bitchord.ko

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * itx014 (12-10): InnerTubeX 0.14 deciphers in Kotlin (quackjs PlayerProgram)
 * with faraday hints; the local EJS solve, its `.failed` marks (fix1208) and the
 * Creator-first "no full player script" marker (fix1209) are gone. vc241/vc242
 * logs: the Creator-first 5 s ask spent its budget on a 20-45 s phone EJS solve
 * and then the normal walk solved again. Now every walk (normal, proxy,
 * Creator-first) must hand the same cipher service the real player URL, and the
 * config parser must share that cipher's single player download.
 *
 * Was: fix1208/fix1209 tests on KoEjsFailureCache / creatorConfig; their subject
 * no longer exists, so they are replaced by these wiring checks, which fail on
 * the fix1209 code (it still had the marker and no shared cipher in the parser).
 */
class KoEjsMarkScopeTest {

    private fun source(path: String): String {
        val root = File(".").canonicalFile
        return listOf("shared/", "", "../shared/")
            .map { File(root, "${it}src/jvmSharedMain/kotlin/com/music/bitchord/$path") }
            .first { it.exists() }
            .readText()
    }

    private val resolver by lazy { source("data/innertube/InnerTubeXResolver.kt") }

    @Test
    fun `no walk refuses the full player script any more`() {
        assertFalse(resolver.contains("bitchord_no_full_player"), "Creator-first marker must be gone")
        assertFalse(resolver.contains("creatorConfig"), "Creator-first gets no rewritten player config")
        assertFalse(resolver.contains("KoPlayerUrlTap"), "no interceptor answers base.js locally")
        assertFalse(resolver.contains("KoEjsFailureCache"), "no failure mark may reach a walk")
        assertFalse(resolver.contains("ejsPreprocess"), "no local EJS solve")
    }

    @Test
    fun `every walk parses with the one shared cipher`() {
        assertTrue(resolver.contains("YtConfigParserImpl(http, innerTube, remoteStore, logger, cipherService = cipherService)"), "normal walk")
        assertEquals(
            2,
            Regex(Regex.escape("YtConfigParserImpl(proxyHttp, proxyInnerTube, proxyRemoteStore, logger, cipherService = proxyCipherService)"))
                .findAll(resolver).count(),
            "proxy walk and Creator-first walk",
        )
        assertTrue(resolver.contains("private val proxyCipherService get() = cipherService"), "one cipher for all walks")
        assertFalse(resolver.contains("::playerConfig)"), "no per-walk player config rewrite")
    }

    @Test
    fun `the old EJS sources are deleted`() {
        val root = File(".").canonicalFile
        val shared = listOf("shared/", "", "../shared/").map { File(root, it) }.first { File(it, "src/jvmSharedMain").exists() }
        assertFalse(File(shared, "src/jvmSharedMain/kotlin/com/music/bitchord/ko/KoEjsPlayerPrep.kt").exists())
        assertFalse(File(shared, "../app/src/main/java/com/music/bitchord/ko/KoEjsQuickJs.kt").exists())
    }
}
