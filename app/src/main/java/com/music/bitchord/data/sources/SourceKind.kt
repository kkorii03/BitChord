package com.music.bitchord.data.sources

/**
 * The kinds of source this build knows how to talk to.
 *
 * Fixed and small on purpose. **[rank] is the order sources are tried** — see
 * `SourceRegistry.active()`, which sorts on it — so the sources a user added
 * come first, then Telegram and the legacy built-in module kind, then
 * JioSaavn, then YouTube Music. Adding a source means adding a [MusicSource]
 * implementation and an entry here, which is the point — every protocol the
 * app speaks is one someone can read in this repo, and a source can't teach
 * the app a new way to behave after it ships.
 *
 * What varies per *instance* — which index, whose module — is [SourceConfig].
 */
enum class SourceKind(
    val label: String,
    val detail: String,
    /** The chips under the name on the sources screen. */
    val labels: List<String>,
    /** Whether an instance needs a URL before it can do anything — and so needs an editor. */
    val needsServer: Boolean,
    /** Whether this kind can serve bit-exact audio when asked. */
    val canServeLossless: Boolean,
    /**
     * Whether this kind answers quickly enough to be worth asking *before* a
     * track is played, so its copy can be pinned and cached ahead of time.
     *
     * Measured on this device, the gap is not close: JioSaavn answers a search
     * and hands back a stream URL in about 0.4s, while a module index takes
     * 7-13s to walk its backends — and read-ahead runs on the track *after* the
     * one playing, so a lookup that slow is usually still going when the
     * listener arrives. A wasted JioSaavn resolve costs one HTTP round trip; a
     * wasted module resolve costs a QuickJS engine, an index fetch and several
     * backend searches. The first is worth spending speculatively and the
     * second is not.
     *
     * False for [YOUTUBE] as well, though it *is* warmed ahead of time — that
     * happens through its own read-ahead in
     * [AudioCache][com.music.bitchord.playback.AudioCache], which speaks video
     * ids directly and needs no cross-source match to find the track.
     */
    val worthPrefetching: Boolean = false,
    /**
     * Where this kind sits in the walk, low first.
     *
     * Separate from [ordinal] because two kinds share a position: an addon and
     * a module index are both sources the user added on purpose, and which of
     * *those* is asked first is theirs to set by dragging — see
     * [SourceRegistry.reorderAddons][com.music.bitchord.data.sources.SourceRegistry.reorderAddons].
     * Sorting on `ordinal` made that impossible to express: a stable sort would
     * always put every addon ahead of every module index whatever order the
     * list was in, so the drag would have moved a row on screen and changed
     * nothing about what was actually asked first.
     */
    val rank: Int,
) {
    /**
     * An addon server the user pointed at themselves.
     *
     * The one kind that can be added on the sources screen, and the answer to
     * "who supplies the catalogue" now that it is nobody this app ships with.
     * An addon is a plain HTTP server — `/manifest.json`, `/search`, `/stream`,
     * JSON both ways — so unlike [MODULE] there is no code to download and
     * nothing to sandbox: the app asks questions and reads answers.
     *
     * Any number may be configured, tried in the order they were added, which
     * is why this carries no single-instance rule of the sort [CUSTOM_MODULE]
     * had. Declared first so a source the user chose on purpose is asked before
     * anything the app fell back to.
     */
    ADDON(
        label = "애드온",
        detail = "직접 운영하거나 링크로 받은 애드온 서버입니다. 일반 HTTP로 검색 및 " +
            "스트리밍하며, 코드를 다운로드하거나 실행하지 않습니다.",
        labels = listOf("FLAC", "무손실", "고해상도 무손실"),
        needsServer = true,
        canServeLossless = true,
        // Literal, not [USER_ADDED]: an enum entry is constructed before
        // its own companion exists.
        rank = 0,
    ),

    /**
     * A module index the user pointed at themselves.
     *
     * Legacy, and no longer offered: the sources screen has no way to add one
     * and [ADDON] is what that entry point creates now. Kept as a kind so an
     * index configured by an earlier build keeps working for whoever still has
     * one — same protocol as [MODULE], served by the same [ModuleSource].
     */
    CUSTOM_MODULE(
        label = "사용자 지정 모듈",
        detail = "직접 지정한 호환 모듈 인덱스입니다. 기본 제공 인덱스보다 먼저 시도됩니다.",
        labels = listOf("FLAC", "무손실", "고해상도 무손실", "플러그인"),
        needsServer = true,
        canServeLossless = true,
        // Literal, not [USER_ADDED]: an enum entry is constructed before
        // its own companion exists.
        rank = 0,
    ),

    /**
     * A URL to a compatible module-index JSON.
     *
     * The index lists JS plugin descriptors; each plugin ships a JS file
     * that exports `searchTracks()` and `getTrackStreamUrl()`. The app
     * fetches the index, loads each plugin's JS into a QuickJS sandbox,
     * and calls those functions.
     *
     * The JS runs in a sandboxed QuickJS VM with no access to the Android
     * runtime, only to a wired-in `fetch()` implementation.
     *
     * Legacy, and no longer created by anything: this kind was only ever
     * seeded from a build-time index URL, which this build no longer carries.
     * [SourceRegistry.init] drops any left over from an install that did. Kept
     * so the enum a stored config names still exists — see the decode there,
     * which loses an entry whose kind it cannot resolve.
     */
    MODULE(
        label = "모듈 소스",
        detail = "호환 모듈 인덱스의 URL입니다. 모듈은 Tidal, Qobuz, Apple Music 등에서 " +
            "검색 및 스트리밍할 수 있는 플러그인입니다.",
        labels = listOf("FLAC", "무손실", "고해상도 무손실", "플러그인"),
        needsServer = true,
        canServeLossless = true,
        rank = 2, // [KO] muzo: was 1; every built-in moved back one so Muzo can sit ahead of them
    ),

    /**
     * [KO] muzo (11-30): a FLAC looked up by the row's own YouTube id at
     * data.kouzu.in. Identity-exact, so it is asked before the search-based
     * built-ins and after every source the user added. Never searched, never
     * asked about a video row, and absent entirely while the build carries no
     * key — see [com.music.bitchord.ko.KoMuzo].
     */
    MUZO(
        label = "Muzo",
        detail = "유튜브 곡 ID로 FLAC 원본(최대 24비트)을 찾습니다. 하루 100회까지 무료입니다.",
        labels = listOf("FLAC", "무손실", "고해상도 무손실"),
        needsServer = false,
        canServeLossless = true,
        rank = 1,
    ),

    /**
     * Music files the listener's own Telegram account can reach.
     *
     * Ported from Hexclyde/bitchord-morphe-patches (GPL-3.0-or-later), reduced
     * to server-side search and progressive playback. It ranks above YouTube
     * because a Telegram channel usually holds the FLAC/ALAC the catalogue
     * streams lossily; it ships switched off until the listener signs in and
     * chooses the chats to search.
     */
    TELEGRAM(
        label = "텔레그램",
        detail = "로그인한 텔레그램 계정에서 선택한 채팅의 오디오 파일을 검색합니다. " +
            "FLAC·WAV·ALAC 원본을 스트리밍하며, 검색할 때만 연결합니다.",
        labels = listOf("FLAC", "무손실", "채팅 검색"),
        needsServer = false,
        canServeLossless = true,
        rank = 2, // [KO] muzo: was 1
    ),

    JIOSAAVN(
        label = "JioSaavn",
        detail = "최대 320kbps AAC/MP4로 스트리밍하는 선택형 소스입니다. 카탈로그 매칭 시 다른 노래가 선택될 수 있습니다.",
        labels = listOf("고품질", "320kbps"),
        needsServer = false,
        canServeLossless = false,
        worthPrefetching = true,
        rank = 3, // [KO] muzo: was 2
    ),

    /**
     * The source the app was built on, listed here so it always has a fixed
     * place: second, behind the module source. It cannot be removed — see
     * [SourceRegistry]. Nothing else in the app can supply a home feed, a
     * radio station or a related-tracks queue.
     */
    YOUTUBE(
        label = "YouTube Music",
        detail = "Opus 최대 약 171kbps의 전체 카탈로그입니다. 손실 압축이며, " +
            "무손실 버전은 제공되지 않습니다.",
        labels = listOf("손실 압축", "전체 카탈로그", "라디오"),
        needsServer = false,
        canServeLossless = false,
        rank = 4, // [KO] muzo: was 3
    ),
    ;

    /** Whether this is a source the user configured, rather than one that ships. */
    val isUserAdded: Boolean get() = rank == USER_ADDED

    companion object {
        /**
         * The shared rank of every source the user added. Their order among
         * themselves is the stored list order, which is what a drag rewrites.
         */
        const val USER_ADDED = 0
    }
}
