package io.github.beingnoability.uvuplayer.ui.player

import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackIntentTest {

    @Test
    fun `only emits PLAY when foreground, surfaceAttached, userWantPlay, NORMAL audioFocus, and resumeApplied all hold`() {
        val pausedReady = PlayerState(status = PlaybackStatus.READY, paused = true)
        var intent = PlaybackIntent(loadId = 1L, foreground = false, surfaceAttached = false, userWantPlay = true, resumeApplied = false)

        assertEquals(PlaybackAction.NONE, reconcile(intent, pausedReady))

        intent = intent.onForegroundChanged(true)
        assertEquals(PlaybackAction.NONE, reconcile(intent, pausedReady))

        intent = intent.onSurfaceAttachedChanged(true)
        assertEquals(PlaybackAction.NONE, reconcile(intent, pausedReady))

        intent = intent.onResumeResolved(targetMs = 15_000L, applied = true)
        assertTrue(intent.shouldPlay)
        assertEquals(PlaybackAction.PLAY, reconcile(intent, pausedReady))

        // Already playing -> NONE (idempotent)
        val playing = PlayerState(status = PlaybackStatus.PLAYING, paused = false)
        assertEquals(PlaybackAction.NONE, reconcile(intent, playing))
    }

    @Test
    fun `permanent AUDIOFOCUS_LOSS sets userWantPlay false and prevents foreground return sneak playback`() {
        val playing = PlayerState(status = PlaybackStatus.PLAYING, paused = false)
        val paused = PlayerState(status = PlaybackStatus.PAUSED, paused = true)

        var intent = PlaybackIntent(loadId = 1L, foreground = true, surfaceAttached = true, userWantPlay = true, resumeApplied = true)
        intent = intent.onAudioFocusPermanentLoss()
        assertFalse(intent.userWantPlay)
        assertEquals(PlaybackAction.PAUSE, reconcile(intent, playing))

        // Background + foreground + surface reattach + late GAIN must NOT auto-play!
        intent = intent.onForegroundChanged(false).onSurfaceAttachedChanged(false)
        intent = intent.onForegroundChanged(true).onSurfaceAttachedChanged(true).onAudioFocusGain()
        assertEquals(PlaybackAction.NONE, reconcile(intent, paused))

        // Only explicit user play resumes playback
        intent = intent.onUserPlay()
        assertEquals(PlaybackAction.PLAY, reconcile(intent, paused))
    }

    @Test
    fun `transient audio focus loss pauses and auto-resumes on gain unless user manually pauses`() {
        val playing = PlayerState(status = PlaybackStatus.PLAYING, paused = false)
        val paused = PlayerState(status = PlaybackStatus.PAUSED, paused = true)

        var intent = PlaybackIntent(loadId = 2L, foreground = true, surfaceAttached = true, userWantPlay = true, resumeApplied = true)
        intent = intent.onAudioFocusTransientLoss()
        assertEquals(AudioFocusState.TRANSIENT_LOSS, intent.audioFocusState)
        assertEquals(PlaybackAction.PAUSE, reconcile(intent, playing))

        // Focus regained -> auto-resumes
        intent = intent.onAudioFocusGain()
        assertEquals(AudioFocusState.NORMAL, intent.audioFocusState)
        assertEquals(PlaybackAction.PLAY, reconcile(intent, paused))

        // Transient loss + user manual pause -> clears auto-resume so GAIN does NOT resume!
        intent = intent.onAudioFocusTransientLoss().onUserPause()
        assertFalse(intent.userWantPlay)
        assertEquals(AudioFocusState.NORMAL, intent.audioFocusState)
        intent = intent.onAudioFocusGain()
        assertEquals(PlaybackAction.NONE, reconcile(intent, paused))
    }

    @Test
    fun `reconcile short-circuits ENDED and ERROR states and preserves foreground and surface across onNewLoad`() {
        val intent = PlaybackIntent(loadId = 3L, foreground = true, surfaceAttached = true, userWantPlay = true, resumeApplied = true)

        assertEquals(PlaybackAction.NONE, reconcile(intent, PlayerState(status = PlaybackStatus.ENDED, paused = true, eof = true)))
        assertEquals(PlaybackAction.NONE, reconcile(intent, PlayerState(status = PlaybackStatus.ERROR, paused = true, error = "boom")))

        val next = intent.onUserPause().onNewLoad(4L)
        assertEquals(4L, next.loadId)
        assertTrue(next.foreground)
        assertTrue(next.surfaceAttached)
        assertTrue(next.userWantPlay)
        assertFalse(next.resumeApplied)
    }
}
