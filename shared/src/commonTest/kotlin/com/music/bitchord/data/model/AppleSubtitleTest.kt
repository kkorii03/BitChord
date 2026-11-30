package com.music.bitchord.data.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppleSubtitleTest {

    @Test
    fun cardsAreClassifiedByTheirIds() {
        assertEquals(AppleCardKind.SONG, appleCardKind("dQw4w9WgXcQ", null))
        assertEquals(AppleCardKind.ALBUM, appleCardKind(null, "MPREb_abc"))
        assertEquals(AppleCardKind.ALBUM, appleCardKind(null, "OLAK5uy_abc"))
        assertEquals(AppleCardKind.PLAYLIST, appleCardKind(null, "VLPLabc"))
        assertEquals(AppleCardKind.PLAYLIST, appleCardKind(null, "VLLM"))
        assertEquals(AppleCardKind.ARTIST, appleCardKind(null, "UCabc"))
        assertEquals(AppleCardKind.ARTIST, appleCardKind(null, "weird", isArtist = true))
        assertNull(appleCardKind(null, "local:downloads"))
    }

    @Test
    fun declaredSearchTypesMapToTheSameKinds() {
        assertEquals(AppleCardKind.ALBUM, appleCardKind(BrowseType.ALBUM))
        assertEquals(AppleCardKind.PLAYLIST, appleCardKind(BrowseType.PLAYLIST))
        assertEquals(AppleCardKind.ARTIST, appleCardKind(BrowseType.ARTIST))
        assertNull(appleCardKind(BrowseType.OTHER))
    }

    @Test
    fun aSongKeepsItsArtistAndDropsTheTypeWord() {
        assertEquals("Chelsea Wolfe", appleSubtitleCredit("Song • Chelsea Wolfe"))
        assertEquals("My Chemical Romance", appleSubtitleCredit("노래 • My Chemical Romance"))
    }

    @Test
    fun anAlbumKeepsItsArtistAndDropsTheYear() {
        assertEquals("Radiohead", appleSubtitleCredit("Album • Radiohead • 1997"))
        assertEquals("Bruno Mars", appleSubtitleCredit("앨범 • Bruno Mars • 2026년"))
    }

    @Test
    fun aPlaylistKeepsItsMaker() {
        assertEquals("YouTube Music", appleSubtitleCredit("Playlist • YouTube Music"))
        assertNull(appleSubtitleCredit("재생목록 • 자동 생성"))
    }

    @Test
    fun youtubeTalliesAreNotCredits() {
        assertNull(appleSubtitleCredit("1.2M plays"))
        assertNull(appleSubtitleCredit("1.2M subscribers"))
        assertNull(appleSubtitleCredit("1723만회 재생"))
        assertNull(appleSubtitleCredit("조회수 23만회"))
        assertNull(appleSubtitleCredit("구독자 423만명"))
        assertNull(appleSubtitleCredit("월간 시청자 6.19억명"))
    }

    @Test
    fun aTallyBesideANameLeavesTheName() {
        assertEquals("Adele", appleSubtitleCredit("조회수 23만회 • Adele"))
        assertEquals("Adele", appleSubtitleCredit("1.2M subscribers • Adele"))
    }

    @Test
    fun aCoverKeepsItsSingerAfterTheOriginalArtist() {
        // vc79 home showed '야화 / 안예은' for the cover — the singer was gone.
        assertEquals("안예은 · 오화요 커버", appleSubtitleCredit("노래 · 안예은 · 오화요 커버"))
        assertEquals("안예은 · 오화요 커버", appleSubtitleCredit("안예은 · 오화요 커버"))
        assertEquals("Mrs. GREEN APPLE · 오화요 커버", appleSubtitleCredit("Mrs. GREEN APPLE · 오화요 커버"))
    }

    @Test
    fun aCommaIsPartOfANameNotASeparator() {
        assertEquals("A, B", appleSubtitleCredit("Song • A, B"))
    }

    @Test
    fun aSongRowNamesOnlyItsArtist() {
        assertEquals("aespa", appleSubtitleLine(AppleCardKind.SONG, "노래", "aespa"))
        assertEquals("Chelsea Wolfe", appleSubtitleLine(AppleCardKind.SONG, "Song", "Chelsea Wolfe"))
    }

    @Test
    fun everyOtherRowKeepsItsKind() {
        assertEquals("앨범 · aespa", appleSubtitleLine(AppleCardKind.ALBUM, "앨범", "aespa"))
        assertEquals("재생목록 · aespa", appleSubtitleLine(AppleCardKind.PLAYLIST, "재생목록", "aespa"))
        assertEquals("아티스트", appleSubtitleLine(AppleCardKind.ARTIST, "아티스트", "aespa"))
    }

    @Test
    fun aSongWithoutACreditKeepsItsKind() {
        assertEquals("노래", appleSubtitleLine(AppleCardKind.SONG, "노래", null))
        assertEquals("노래", appleSubtitleLine(AppleCardKind.SONG, "노래", "   "))
    }

    // tour1201 home-search-3: a playlist header credit kept "조회수 26만회".
    @Test
    fun aHeaderPartThatCountsIsATallyNotAName() {
        assertTrue(isSubtitleTally("조회수 26만회"))
        assertTrue(isSubtitleTally(" 1.2M views "))
        assertTrue(isSubtitleTally("구독자"))
        assertFalse(isSubtitleTally("Gan2M"))
        assertFalse(isSubtitleTally("21 Savage"))
        assertFalse(isSubtitleTally("50 Cent"))
    }

    // review: the album header filters every part through the tally test now.
    @Test
    fun aBandNamedForALengthIsNotATally() {
        assertFalse(isSubtitleTally("5 Seconds of Summer"))
        assertFalse(isSubtitleTally("30 Seconds to Mars"))
        assertEquals("5 Seconds of Summer", appleSubtitleCredit("Album • 5 Seconds of Summer • 2018"))
        assertTrue(isSubtitleTally("45 minutes"))
        assertTrue(isSubtitleTally("1 hour, 5 minutes"))
    }

    // tour1201 library-4: a playlist header drew "장재훈, 트랙 73개" over "플레이리스트 · 73곡".
    @Test
    fun aKoreanTrackCountIsATallyNotAName() {
        assertTrue(isSubtitleTally("트랙 73개"))
        assertTrue(isSubtitleTally("노래 12곡"))
        assertTrue(isSubtitleTally("트랙 1,204개"))
        assertFalse(isSubtitleTally("장재훈"))
        assertFalse(isSubtitleTally("노래"))
    }

    // tour1201 home-search-2: a music-video card drew "Kis-My-Ft2 • 조회수 809만회".
    @Test
    fun aVideoCardKeepsOnlyItsArtist() {
        assertEquals("Kis-My-Ft2", appleSubtitleCredit("Kis-My-Ft2 • 조회수 809만회"))
        assertEquals("TREASURE (트레저)", appleSubtitleCredit("TREASURE (트레저) • 조회수 1.1억회"))
        assertEquals("IVE", appleSubtitleCredit("IVE • 1.2M views"))
    }
}
