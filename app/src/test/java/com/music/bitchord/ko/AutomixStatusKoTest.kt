package com.music.bitchord.ko

import com.music.bitchord.ko.AutomixStatusKo.Label
import com.music.bitchord.ko.AutomixStatusKo.Language
import com.music.bitchord.ko.AutomixStatusKo.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Automix status line must read like v1.9 in English and like Apple Music
 * Korea in Korean: noun labels, formal 합니다체, no casual 해요체.
 */
class AutomixStatusKoTest {

    @Test
    fun `a plan made for the previous pair does not count down on the next song`() {
        // vc192: WINTER FLOWER -> Titanium planned, then Titanium playing with
        // the same "필터 믹스 203초 후" line from the old pair.
        val planned = "nVSZsRM3-IE" to "Q6dWAkdnGrI"
        assertTrue(AutomixStatusKo.planDescribes(planned, "nVSZsRM3-IE", "Q6dWAkdnGrI"))
        assertFalse(AutomixStatusKo.planDescribes(planned, "Q6dWAkdnGrI", "YttXwTpAOB0"))
        assertFalse(AutomixStatusKo.planDescribes(planned, "nVSZsRM3-IE", "YttXwTpAOB0"))
        assertFalse(AutomixStatusKo.planDescribes(null, "nVSZsRM3-IE", "Q6dWAkdnGrI"))
    }

    @Test
    fun `a video pair with Automix on for videos has a plan to show`() {
        assertEquals(
            null,
            KoMixPreviewWhy.reason(
                automixOn = true, inParty = false, bitPerfect = false, hasNext = true, durationKnown = true,
                pairSkipped = false, nextUnplayable = false, formatsMix = true, repeatOne = false,
                videoPairPlain = false,
            ),
        )
    }

    @Test
    fun `the popup log names the first rule that stops the plan`() {
        fun why(
            automixOn: Boolean = true,
            inParty: Boolean = false,
            bitPerfect: Boolean = false,
            pairSkipped: Boolean = false,
            formatsMix: Boolean = true,
            videoPairPlain: Boolean = false,
        ) = KoMixPreviewWhy.reason(
            automixOn = automixOn, inParty = inParty, bitPerfect = bitPerfect, hasNext = true, durationKnown = true,
            pairSkipped = pairSkipped, nextUnplayable = false, formatsMix = formatsMix, repeatOne = false,
            videoPairPlain = videoPairPlain,
        )
        assertEquals("automix-off", why(automixOn = false, inParty = true))
        assertEquals("listen-together", why(inParty = true, bitPerfect = true))
        assertEquals("bit-perfect", why(bitPerfect = true, pairSkipped = true))
        assertEquals("pair-skipped", why(pairSkipped = true, formatsMix = false))
        assertEquals("format-mismatch", why(formatsMix = false, videoPairPlain = true))
        assertEquals("video-pair-plain-crossfade", why(videoPairPlain = true))
    }

    @Test
    fun `a paused track shows no mix that the playing path would refuse`() {
        assertTrue(KoMixPreviewWhy.refusesPausedMarker("bit-perfect"))
        assertTrue(KoMixPreviewWhy.refusesPausedMarker("pair-skipped"))
        assertTrue(KoMixPreviewWhy.refusesPausedMarker("next-unplayable"))
        assertTrue(KoMixPreviewWhy.refusesPausedMarker("format-mismatch"))
        // These the paused path already handles itself, or still plans a marker for.
        assertFalse(KoMixPreviewWhy.refusesPausedMarker(null))
        assertFalse(KoMixPreviewWhy.refusesPausedMarker("video-pair-plain-crossfade"))
        assertFalse(KoMixPreviewWhy.refusesPausedMarker("no-duration-yet"))
    }

    @Test
    fun `english waiting and none are unchanged`() {
        assertEquals(
            "Automix · this song: waiting · next: none",
            render(Language.EN, Status.Analysis(Label.Waiting, Label.None)),
        )
    }

    @Test
    fun `korean waiting and none are noun phrases`() {
        assertEquals(
            "자동 믹스 · 현재 노래: 대기 중 · 다음 노래: 없음",
            render(Language.KO, Status.Analysis(Label.Waiting, Label.None)),
        )
    }

    @Test
    fun `english analysis states are unchanged`() {
        val analysed = Label.Analysed(120, "C", modelGrid = true, confidence = 0.82, refining = false)
        assertEquals(
            "Automix · this song: analysed (120 BPM C, model grid 0.82) · next: analysing…",
            render(Language.EN, Status.Analysis(analysed, Label.Analysing)),
        )
        assertEquals(
            "Automix · this song: failed · next: analysed (128 BPM, dsp grid 0.50, refining)",
            render(
                Language.EN,
                Status.Analysis(
                    Label.Failed,
                    Label.Analysed(128, "", modelGrid = false, confidence = 0.5, refining = true),
                ),
            ),
        )
    }

    @Test
    fun `korean analysis states use the Apple Music wording`() {
        val analysed = Label.Analysed(120, "C", modelGrid = true, confidence = 0.82, refining = false)
        assertEquals(
            "자동 믹스 · 현재 노래: 분석됨(120 BPM C, 분석 모드 0.82) · 다음 노래: 분석 중…",
            render(Language.KO, Status.Analysis(analysed, Label.Analysing)),
        )
        assertEquals(
            "자동 믹스 · 현재 노래: 분석 실패 · 다음 노래: 분석됨(128 BPM, 신호 처리 모드 0.50, 다듬는 중)",
            render(
                Language.KO,
                Status.Analysis(
                    Label.Failed,
                    Label.Analysed(128, "", modelGrid = false, confidence = 0.5, refining = true),
                ),
            ),
        )
    }

    @Test
    fun `an english mix line reads as upstream's`() {
        assertEquals(
            "Automix · Bass swap in 12 s · 16 bars · next at 1.020× · groove: one tempo, keys and vocals clear",
            render(Language.EN, mix("bass-swap", "Bass swap", 12, bars = 16, rate = 1.02)),
        )
        assertEquals(
            "Automix · Bass swap now · 16 bars · same tempo · groove: one tempo, keys and vocals clear",
            render(Language.EN, mix("bass-swap", "Bass swap", null, bars = 16, rate = 1.0)),
        )
        assertEquals(
            "Automix · Crossfade in 5 s · 6.5 s · fallback: not analysed in time",
            render(
                Language.EN,
                mix("crossfade", "Crossfade", 5, bars = 0, reasons = listOf("fallback", "not analysed in time")),
            ),
        )
    }

    @Test
    fun `a korean mix line names the style and why`() {
        assertEquals(
            "자동 믹스 · 베이스 교체 12초 후 · 16마디 · 다음 곡 1.020배 · 템포와 조성이 잘 맞음",
            render(Language.KO, mix("bass-swap", "Bass swap", 12, bars = 16, rate = 1.02)),
        )
        assertEquals(
            "자동 믹스 · 크로스페이드 5초 후 · 6.5초 · 분석 전",
            render(
                Language.KO,
                mix("crossfade", "Crossfade", 5, bars = 0, reasons = listOf("fallback", "not analysed in time")),
            ),
        )
    }

    @Test
    fun `korean leaves out a reason it does not know`() {
        assertEquals(
            "자동 믹스 · 필터 스윕 지금 · 8마디 · 같은 템포",
            render(
                Language.KO,
                mix("filter-sweep", "Filter sweep", null, bars = 8, reasons = listOf("groove", "something new")),
            ),
        )
    }

    @Test
    fun `every mix style has a Korean name`() {
        for (style in com.music.bitchord.playback.smart.MixStyleId.entries) {
            val line = render(Language.KO, mix(style.id, "x", 3, bars = 0))
            assertFalse("no Korean name for ${style.id}: $line", line.startsWith("자동 믹스 · 믹스 "))
        }
    }

    @Test
    fun `a gapless join says why`() {
        assertEquals(
            "Automix · gapless join in 9 s · same album",
            render(Language.EN, Status.Seam(9, "same album: gapless")),
        )
        assertEquals(
            "자동 믹스 · 끊김 없이 연결 9초 후 · 같은 앨범",
            render(Language.KO, Status.Seam(9, "same album: gapless")),
        )
        assertEquals("자동 믹스 · 끊김 없이 연결 지금", render(Language.KO, Status.Seam(null, null)))
    }

    @Test
    fun `korean output has no casual haeyo endings`() {
        val casual = listOf(
            "하세요", "해 주세요", "해주세요", "보세요", "주세요",
            "있어요", "없어요", "돼요", "할게요", "거예요", "예요", "이에요",
            "나요", "가요",
        )
        val lines = listOf(
            render(Language.KO, Status.Analysis(Label.Waiting, Label.None)),
            render(Language.KO, Status.Analysis(Label.Analysing, Label.Failed)),
            render(Language.KO, Status.Seam(9, "same album: gapless")),
            render(Language.KO, Status.Seam(null, "seeked just before the mix: gapless")),
            render(Language.KO, mix("bass-swap", "Bass swap", 12, bars = 16, rate = 1.02)),
            render(Language.KO, mix("crossfade", "Crossfade", null, bars = 0)),
        )
        for (line in lines) {
            val found = casual.firstOrNull { line.contains(it) }
            assertFalse("casual Korean ('$found'): $line", found != null)
        }
    }

    @Test
    fun `the app language picks Korean only for ko`() {
        assertEquals(Language.KO, AutomixStatusKo.languageFor("ko-KR"))
        assertEquals(Language.KO, AutomixStatusKo.languageFor("ko"))
        assertEquals(Language.EN, AutomixStatusKo.languageFor("en-US"))
        assertEquals(Language.EN, AutomixStatusKo.languageFor(null))
        assertTrue(AutomixStatusKo.languageFor("ko") == Language.KO)
    }

    private fun mix(
        styleId: String,
        styleName: String,
        secondsFromNow: Int?,
        bars: Int,
        rate: Double = 1.0,
        reasons: List<String> = listOf("groove", "one tempo, keys and vocals clear"),
    ) = Status.Mix(
        styleId = styleId,
        styleName = styleName,
        secondsFromNow = secondsFromNow,
        fadeSeconds = 6.5,
        bars = bars,
        beatMatched = bars > 0,
        incomingRate = rate,
        reasons = reasons,
    )

    private fun render(language: Language, status: Status): String =
        AutomixStatusKo.render(language, status)
}
