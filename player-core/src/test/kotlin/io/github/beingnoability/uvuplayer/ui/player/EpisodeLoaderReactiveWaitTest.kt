package io.github.beingnoability.uvuplayer.ui.player

import io.github.beingnoability.uvuplayer.core.player.MediaInfo
import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.core.player.PlayerState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EpisodeLoaderReactiveWaitTest {

    @Test
    fun `awaitMediaMetadataReady wakes immediately when durationMs and video dimensions arrive`() = runBlocking {
        val stateFlow = MutableStateFlow(PlayerState(status = PlaybackStatus.LOADING, durationMs = 0L))
        val mediaInfoFlow = MutableStateFlow<MediaInfo?>(null)

        launch {
            delay(20)
            stateFlow.value = PlayerState(status = PlaybackStatus.READY, durationMs = 1_440_000L)
            delay(20)
            mediaInfoFlow.value = MediaInfo(width = 1920, height = 1080)
        }

        val ready = awaitMediaMetadataReady(
            stateFlow = stateFlow,
            mediaInfoFlow = mediaInfoFlow,
            totalTimeoutMs = 2_000L,
            videoDimensionsGraceMs = 500L,
        )
        assertTrue(ready)
    }

    @Test
    fun `awaitMediaMetadataReady proceeds after grace window for audio-only media without width`() = runBlocking {
        val stateFlow = MutableStateFlow(PlayerState(status = PlaybackStatus.READY, durationMs = 240_000L))
        val mediaInfoFlow = MutableStateFlow<MediaInfo?>(MediaInfo(width = 0, height = 0))

        val ready = awaitMediaMetadataReady(
            stateFlow = stateFlow,
            mediaInfoFlow = mediaInfoFlow,
            totalTimeoutMs = 2_000L,
            videoDimensionsGraceMs = 50L,
        )
        assertTrue(ready)
    }

    @Test
    fun `awaitMediaMetadataReady aborts immediately on playback ERROR`() = runBlocking {
        val stateFlow = MutableStateFlow(PlayerState(status = PlaybackStatus.LOADING, durationMs = 0L))
        val mediaInfoFlow = MutableStateFlow<MediaInfo?>(null)

        launch {
            delay(20)
            stateFlow.value = PlayerState(status = PlaybackStatus.ERROR, error = "boom")
        }

        val ready = awaitMediaMetadataReady(
            stateFlow = stateFlow,
            mediaInfoFlow = mediaInfoFlow,
            totalTimeoutMs = 2_000L,
            videoDimensionsGraceMs = 500L,
        )
        assertFalse(ready)
    }

    @Test
    fun `awaitMediaMetadataReady returns false on timeout when metadata never arrives`() = runBlocking {
        val stateFlow = MutableStateFlow(PlayerState(status = PlaybackStatus.LOADING, durationMs = 0L))
        val mediaInfoFlow = MutableStateFlow<MediaInfo?>(null)

        val ready = awaitMediaMetadataReady(
            stateFlow = stateFlow,
            mediaInfoFlow = mediaInfoFlow,
            totalTimeoutMs = 60L,
            videoDimensionsGraceMs = 50L,
        )
        assertFalse(ready)
    }
}
