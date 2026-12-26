package com.music.bitchord.ko

import com.music.bitchord.data.LocaleTags
import java.util.Locale

/**
 * The Automix status line under the stream stats, in the app's language.
 *
 * [CrossfadeController.describeAutomix] keeps building upstream's parts; this file
 * only chooses the wording, so the English line stays byte-for-byte what v1.12
 * produces and Korean gets Apple Music Korea's noun phrases and 합니다체.
 */
object AutomixStatusKo {

    enum class Language { EN, KO }

    /**
     * Whether the controller's last plan was made for the pair playing now.
     * A plan made for the previous pair kept the line counting down to a mix
     * the playing song never had (vc192: "필터 믹스 203초 후" on two covers).
     */
    fun planDescribes(planPair: Pair<String, String>?, currentId: String, nextId: String): Boolean =
        planPair != null && planPair.first == currentId && planPair.second == nextId

    sealed interface Label {
        data object None : Label
        data object Waiting : Label
        data object Analysing : Label
        data object Failed : Label
        data class Analysed(
            val bpm: Int,
            val key: String,
            val modelGrid: Boolean,
            val confidence: Double,
            val refining: Boolean,
        ) : Label
    }

    sealed interface Status {
        /** Two songs joined without a mix. [reason] is the plan's own, shown up to its colon. */
        data class Seam(val secondsFromNow: Int?, val reason: String?) : Status

        /** A planned mix, in [com.music.bitchord.playback.smart.MixPlanner]'s terms. */
        data class Mix(
            /** [com.music.bitchord.playback.smart.MixStyleId.id]. */
            val styleId: String,
            val styleName: String,
            val secondsFromNow: Int?,
            val fadeSeconds: Double,
            val bars: Int,
            val beatMatched: Boolean,
            val incomingRate: Double,
            /** The strategy that picked the style, then why. */
            val reasons: List<String>,
        ) : Status

        data class Analysis(val current: Label, val next: Label?) : Status
    }

    /** The same source the rest of playback uses for the app language. */
    fun languageFor(tag: String?): Language =
        if (LocaleTags.normalizeAppTag(tag) == "ko") Language.KO else Language.EN

    fun render(language: Language, status: Status): String = when (language) {
        Language.EN -> english(status)
        Language.KO -> korean(status)
    }

    private fun english(status: Status): String = when (status) {
        is Status.Seam ->
            "Automix · gapless join ${whenEnglish(status.secondsFromNow)}" +
                seamWhy(status.reason)?.let { " · $it" }.orEmpty()

        is Status.Mix -> {
            val length = if (status.bars > 0) {
                "${status.bars} bars"
            } else {
                "${"%.1f".format(Locale.ROOT, status.fadeSeconds)} s"
            }
            val stretch = when {
                !status.beatMatched -> ""
                kotlin.math.abs(status.incomingRate - 1) < 0.0005 -> " · same tempo"
                else -> " · next at ${"%.3f".format(Locale.ROOT, status.incomingRate)}×"
            }
            val why = status.reasons.take(2).joinToString(": ").takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            "Automix · ${status.styleName.ifBlank { "mix" }} ${whenEnglish(status.secondsFromNow)} · $length$stretch$why"
        }

        is Status.Analysis ->
            "Automix · this song: ${labelEnglish(status.current)} · next: ${labelEnglish(status.next)}"
    }

    private fun korean(status: Status): String = when (status) {
        is Status.Seam ->
            "자동 믹스 · 끊김 없이 연결 ${whenKorean(status.secondsFromNow)}" +
                seamWhy(status.reason)?.let(::seamKorean)?.let { " · $it" }.orEmpty()

        is Status.Mix -> {
            val length = if (status.bars > 0) {
                "${status.bars}마디"
            } else {
                "${"%.1f".format(Locale.ROOT, status.fadeSeconds)}초"
            }
            val stretch = when {
                !status.beatMatched -> ""
                kotlin.math.abs(status.incomingRate - 1) < 0.0005 -> " · 같은 템포"
                else -> " · 다음 곡 ${"%.3f".format(Locale.ROOT, status.incomingRate)}배"
            }
            val why = status.reasons.getOrNull(1)?.let(::whyKorean)?.let { " · $it" }.orEmpty()
            "자동 믹스 · ${styleKorean(status.styleId)} ${whenKorean(status.secondsFromNow)} · $length$stretch$why"
        }

        is Status.Analysis ->
            "자동 믹스 · 현재 노래: ${labelKorean(status.current)} · 다음 노래: ${labelKorean(status.next)}"
    }

    private fun whenEnglish(seconds: Int?): String = seconds?.let { "in $it s" } ?: "now"

    private fun whenKorean(seconds: Int?): String = seconds?.let { "${it}초 후" } ?: "지금"

    /** What a seam's reason says before its colon, as upstream's line shows it. */
    private fun seamWhy(reason: String?): String? = reason?.substringBefore(":")?.takeIf { it.isNotBlank() }

    private fun labelEnglish(label: Label?): String = when (label) {
        null, Label.None -> "none"
        Label.Analysing -> "analysing…"
        Label.Waiting -> "waiting"
        Label.Failed -> "failed"
        is Label.Analysed -> {
            val key = label.key.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
            val grid = if (label.modelGrid) "model grid" else "dsp grid"
            val refining = if (label.refining) ", refining" else ""
            "analysed (${label.bpm} BPM$key, $grid ${"%.2f".format(Locale.ROOT, label.confidence)}$refining)"
        }
    }

    private fun labelKorean(label: Label?): String = when (label) {
        null, Label.None -> "없음"
        Label.Analysing -> "분석 중…"
        Label.Waiting -> "대기 중"
        Label.Failed -> "분석 실패"
        is Label.Analysed -> {
            val key = label.key.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
            val grid = if (label.modelGrid) "분석 모드" else "신호 처리 모드"
            val refining = if (label.refining) ", 다듬는 중" else ""
            "분석됨(${label.bpm} BPM$key, $grid ${"%.2f".format(Locale.ROOT, label.confidence)}$refining)"
        }
    }

    private fun styleKorean(styleId: String): String = when (styleId) {
        "seam" -> "끊김 없이 연결"
        "crossfade" -> "크로스페이드"
        "soft-landing" -> "부드러운 연결"
        "filter-handover" -> "필터 전환"
        "echo-out" -> "에코 아웃"
        "bass-swap" -> "베이스 교체"
        "filter-sweep" -> "필터 스윕"
        "early-handover" -> "빠른 전환"
        "quick-swap" -> "짧은 전환"
        "beat-echo-out" -> "박자 에코 아웃"
        else -> "믹스"
    }

    /**
     * [com.music.bitchord.playback.smart.MixStrategy]'s reasons. One this list
     * does not know is left out: it is an English diagnostic, not something to
     * show a Korean listener.
     */
    private fun whyKorean(why: String): String? = when (why) {
        "one tempo, keys and vocals clear" -> "템포와 조성이 잘 맞음"
        "one tempo, but the keys or the vocals clash: kept short" -> "조성 또는 보컬이 겹쳐 짧게"
        "tempi too far apart to match: placed on the phrase" -> "템포 차이로 마디에 맞춤"
        "a loose pulse: no beat mix" -> "박자가 자유로운 곡"
        "not analysed in time" -> "분석 전"
        "this song has no beat grid at its end" -> "끝부분 박자 정보 없음"
        "no strategy fits" -> "기본 전환"
        else -> null
    }

    private fun seamKorean(why: String): String? = when {
        why == "same album" -> "같은 앨범"
        why == "seeked too near the end" || why == "seeked just before the mix" -> "끝부분으로 이동함"
        why == "spoken word" -> "음성 콘텐츠"
        why == "live or classical" -> "라이브 또는 클래식"
        why.endsWith(" s left") -> "남은 시간 부족"
        else -> null
    }
}
