package io.github.beingnoability.uvuplayer.danmaku.render

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuConfig
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

@Composable
fun DanmakuLayer(
    positionFlow: StateFlow<Long>,
    playbackStateFlow: StateFlow<PlaybackStatusSnapshot>,
    seekEvents: Flow<Long>,
    entries: List<DanmakuEntry>,
    config: DanmakuConfig,
    modifier: Modifier = Modifier,
    isTv: Boolean = false,
) {
    if (!config.enabled || entries.isEmpty()) return

    val engine = remember(config.engineType, isTv) { createDanmakuEngine(config.engineType, isTv = isTv) }
    val seekPosition = remember(engine) { mutableLongStateOf(0L) }
    val seekGeneration = remember(engine) { mutableLongStateOf(0L) }
    val playbackState by playbackStateFlow.collectAsStateWithLifecycle()

    DisposableEffect(engine) {
        onDispose { engine.dispose() }
    }

    LaunchedEffect(seekEvents, engine) {
        seekEvents.collect { targetMs ->
            seekPosition.longValue = targetMs
            seekGeneration.longValue++
        }
    }

    LaunchedEffect(playbackState.speed, engine) {
        engine.setRate(playbackState.speed)
    }

    DanmakuCanvas(
        engine = engine,
        entries = entries,
        config = config,
        positionFlow = positionFlow,
        frozen = playbackState.isPaused || playbackState.isBuffering || !playbackState.isPlaying,
        seekPositionMs = seekPosition.longValue,
        seekGeneration = seekGeneration.longValue,
        modifier = modifier,
    )
}
