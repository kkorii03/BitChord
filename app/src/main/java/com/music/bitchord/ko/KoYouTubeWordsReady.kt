package com.music.bitchord.ko

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription

internal class KoYouTubeWordsReady {
    private val saved = MutableSharedFlow<String>()

    suspend fun kept(videoId: String) = saved.emit(videoId)

    suspend fun await(videoId: String, alreadyKept: suspend () -> Boolean) {
        saved.onSubscription {
            // Subscribe before checking disk so a concurrent save cannot fall between the two.
            if (alreadyKept()) emit(videoId)
        }.first { it == videoId }
    }
}
