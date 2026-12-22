package io.github.beingnoability.uvuplayer.ext.danmaku.android.render

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuConfig
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

@Composable
fun DanmakuLayer(
    positionFlow: StateFlow<Long>,
    playbackStateFlow: StateFlow<PlaybackStatusSnapshot>,
    seekEvents: Flow<Long>,
    entries: List<DanmakuItem>,
    config: DanmakuConfig,
    modifier: Modifier = Modifier,
    isTv: Boolean = false,
    overlayBrightness: Float = 1.0f,
) {
    if (!config.enabled || entries.isEmpty()) return

    val context = LocalContext.current
    val isConstrainedMemory = remember(context, isTv) {
        if (isTv) {
            true
        } else {
            val is64Bit = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val lowRam = am?.isLowRamDevice == true
            val memInfo = ActivityManager.MemoryInfo()
            val totalMemBytes = if (am != null) {
                am.getMemoryInfo(memInfo)
                memInfo.totalMem
            } else {
                0L
            }
            !is64Bit || lowRam || (totalMemBytes in 1L until 3_500_000_000L)
        }
    }

    val engine = remember(config.engineType, isTv, isConstrainedMemory) {
        createDanmakuEngine(
            type = config.engineType,
            isTv = isTv,
            isConstrainedMemory = isConstrainedMemory,
        )
    }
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
        playbackRate = playbackState.speed,
        seekPositionMs = seekPosition.longValue,
        seekGeneration = seekGeneration.longValue,
        overlayBrightness = overlayBrightness,
        modifier = modifier,
    )
}
