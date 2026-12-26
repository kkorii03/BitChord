package com.music.bitchord.ko

import com.music.bitchord.data.net.ProxyPlayback
import okhttp3.Call

/**
 * [KO] The HTTP client Smart Track Buffering copies a track with.
 *
 * The player picks its client by where the stream URL was minted
 * ([com.music.bitchord.playback.ProxyAwareDataSourceFactory]); a copy fetched
 * with the app's shared client would ask for a proxied URL from the wrong
 * address, and that 403 also makes the resolver forget the URL the player is
 * happily reading. Decided per request, like the player does.
 */
internal val koSmartBufferCalls: Call.Factory = Call.Factory { request ->
    ProxyPlayback.mediaClientFor(request.url.toString()).newCall(request)
}
