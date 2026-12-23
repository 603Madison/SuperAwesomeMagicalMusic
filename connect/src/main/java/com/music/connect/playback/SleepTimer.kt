package com.music.connect.playback

import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest

/** When music should stop: at a time, or when the song playing ends. */
sealed interface SleepTimerState {
    data class At(val endsAtMs: Long) : SleepTimerState
    data object EndOfSong : SleepTimerState
}

/**
 * The sleep timer. Set from the app; PlaybackService carries it out (fading out at the end), so
 * it carries on with the screen off or the app's screens closed, and works in the car too.
 */
class SleepTimer(private val clock: () -> Long = System::currentTimeMillis) {
    private val _state = MutableStateFlow<SleepTimerState?>(null)
    val state: StateFlow<SleepTimerState?> = _state.asStateFlow()

    fun stopIn(minutes: Int) {
        stopAt(clock() + minutes * 60_000L)
    }

    fun stopAt(timeMs: Long) {
        _state.value = SleepTimerState.At(timeMs)
    }

    fun stopAtEndOfSong() {
        _state.value = SleepTimerState.EndOfSong
    }

    fun cancel() {
        _state.value = null
    }

    /**
     * Stops [player] when the timer says to, for as long as this runs: at the time set, fades out
     * over the last few seconds and pauses; for the end of the song, has the player pause there.
     */
    @OptIn(UnstableApi::class)
    suspend fun carryOut(player: ExoPlayer) {
        val listener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM && state.value == SleepTimerState.EndOfSong) cancel()
            }

            // A timer that ran out while the phone slept (the music paused) isn't for the
            // music started the next morning.
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val now = state.value
                if (isPlaying && now is SleepTimerState.At && clock() > now.endsAtMs) cancel()
            }
        }
        player.addListener(listener)
        try {
            state.collectLatest { now ->
                player.pauseAtEndOfMediaItems = now == SleepTimerState.EndOfSong
                if (now !is SleepTimerState.At) return@collectLatest
                // By the clock, a bit at a time: a countdown stops while the phone sleeps (music paused).
                val fadeAt = now.endsAtMs - FADE_MS
                while (clock() < fadeAt) delay((fadeAt - clock()).coerceIn(1, 5_000))
                try {
                    for (step in 1..FADE_STEPS) {
                        player.volume = (FADE_STEPS - step) / FADE_STEPS.toFloat()
                        delay(FADE_MS / FADE_STEPS)
                    }
                    player.pause()
                } finally {
                    // Paused, or the timer was turned off as it faded: at full volume again (the
                    // phone's own volume was never touched).
                    player.volume = 1f
                    if (state.value == now) cancel()
                }
            }
        } finally {
            player.removeListener(listener)
        }
    }

    companion object {
        /** How long the music takes to fade away at the end. */
        const val FADE_MS = 8_000L
        private const val FADE_STEPS = 40

        val CHOICES_MINUTES = listOf(15, 30, 45, 60, 90)
    }
}
