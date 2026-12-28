package io.github.beingnoability.uvuplayer.app

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.core.net.toUri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.media.ExternalLaunchSessionRegistry
import io.github.beingnoability.uvuplayer.core.media.ExternalUriSecurityPolicy
import io.github.beingnoability.uvuplayer.core.media.PlayableMedia
import io.github.beingnoability.uvuplayer.core.media.PlaybackQueue
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.platform.AndroidAppLogger
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 外部拉起专用播放器 Activity（`exported=true, launchMode=standard`）：
 * - 直接运行于调用方任务栈顶，按返回键一步直回调用方、零首页冷启、原生保活 `content://` 临时授权；
 * - 严格先校验/先确认、后抢占（`ActivePlayerHostCoordinator.claimHost`），杜绝任意非法 Intent 掐断正在观看的视频；
 * - 完整实现 MX Player / VLC `return_result` 进度回传（`position` / `duration` / `end_by` / 最后活跃集脱敏 URI）；
 * - 命中已保存 SMB / WebDAV 连接且无内嵌凭据时弹出防点击劫持显式确认弹窗（`filterTouchesWhenObscured` + TV 默认聚焦取消 + 500ms 延迟激活）。
 */
class ExternalPlayerActivity : PlayerActivity() {

    override val isExternalHost: Boolean = true

    private var launchSessionToken: String? = null
    private var returnResultEnabled: Boolean = false
    private var lastActiveSanitizedUri: String? = null
    private var resultAlreadyCommitted: Boolean = false
    private var parseJob: Job? = null
    private val pendingConfirmationState = mutableStateOf<PendingSavedSourceConfirmation?>(null)

    override fun onInitializeHostLaunch(savedInstanceState: Bundle?): Boolean {
        // 进程被杀重建时不依赖 SavedState，直接从 getIntent() 幂等重新解析（弹幕重暂存、已保存源重弹窗确认）
        parseExternalIntentAsync(intent, isNewIntent = false)
        return true
    }

    override fun onHostNewIntent(intent: Intent) {
        setIntent(intent)
        parseJob?.cancel()
        val oldToken = launchSessionToken
        launchSessionToken = null
        ExternalLaunchSessionRegistry.release(oldToken)
        pendingConfirmationState.value = null
        resultAlreadyCommitted = false
        parseExternalIntentAsync(intent, isNewIntent = true)
    }

    private fun parseExternalIntentAsync(targetIntent: Intent?, isNewIntent: Boolean) {
        parseJob?.cancel()
        parseJob = lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                val enableLogs = runSuspendCatching {
                    val repo = SettingsRepositoryProvider.get(applicationContext)
                    repo.awaitLoaded()
                    repo.state.value.logging.enableLogs
                }.getOrDefault(false)
                val logger = if (enableLogs) {
                    runCatching { AndroidAppLogger.get(applicationContext) }.getOrNull()
                } else {
                    null
                }
                ExternalPlaybackIntentParser.parse(
                    context = applicationContext,
                    intent = targetIntent,
                    logger = logger,
                )
            }
            if (isFinishing || isDestroyed) return@launch
            when (outcome) {
                is ExternalIntentParseOutcome.Rejected -> {
                    Toast.makeText(
                        this@ExternalPlayerActivity,
                        getString(outcome.reasonResId),
                        Toast.LENGTH_SHORT,
                    ).show()
                    setResult(RESULT_CANCELED)
                    resultAlreadyCommitted = true
                    finish()
                }
                is ExternalIntentParseOutcome.NeedsSavedSourceConfirmation -> {
                    // 尚未经过用户确认：绝不调用 ActivePlayerHostCoordinator.claimHost() 抢占旧播放宿主
                    returnResultEnabled = outcome.pending.returnResult
                    lastActiveSanitizedUri = outcome.pending.sanitizedOriginalUri
                    pendingConfirmationState.value = outcome.pending
                }
                is ExternalIntentParseOutcome.Ready -> {
                    activateValidatedLaunch(outcome.launch, forceReload = isNewIntent)
                }
            }
        }
    }

    private fun activateValidatedLaunch(launch: ExternalParsedLaunchReady, forceReload: Boolean) {
        val oldToken = launchSessionToken
        if (oldToken != null && oldToken != launch.launchSessionToken) {
            ExternalLaunchSessionRegistry.release(oldToken)
        }
        launchSessionToken = launch.launchSessionToken
        returnResultEnabled = launch.returnResult
        lastActiveSanitizedUri = launch.sanitizedOriginalUri
        pendingConfirmationState.value = null

        // 安全校验及用户确认全部通过后，正式认领进程单活播放权并串行抢占旧宿主
        ActivePlayerHostCoordinator.claimHost(this)
        activeLaunchRequestState.value = launch.request
        if (forceReload) {
            activeLaunchForceReloadSeq.intValue = activeLaunchForceReloadSeq.intValue + 1
        }
    }

    override fun onHostQueueSelectionCommitted(
        index: Int,
        updatedQueue: PlaybackQueue,
        selectedItem: PlayableMedia,
    ) {
        // video_list 切集时追踪最后活跃集的脱敏 URI，确保退出回传进度与正确分集匹配
        lastActiveSanitizedUri = ExternalUriSecurityPolicy.stripUrlSecrets(
            selectedItem.contentUri ?: selectedItem.url,
        )
    }

    override fun onHostTerminalPlaybackCompleted() {
        if (returnResultEnabled && !isFinishing && !isDestroyed) {
            commitExternalResultIfNeeded(completedNormally = true)
            finish()
        }
    }

    override fun onBeforeHostFinish(completedNormally: Boolean) {
        if (pendingConfirmationState.value != null) {
            pendingConfirmationState.value = null
            if (!resultAlreadyCommitted) {
                setResult(RESULT_CANCELED)
                resultAlreadyCommitted = true
            }
            return
        }
        commitExternalResultIfNeeded(completedNormally = completedNormally)
    }

    override fun preemptForNewHost(): Deferred<Unit> {
        if (pendingConfirmationState.value != null) {
            // 正处于确认弹窗态被抢占：视为取消，立即释放 token；若此前通过 onNewIntent 仍在运行旧引擎，仍须同步释放防双核并行
            pendingConfirmationState.value = null
            if (!resultAlreadyCommitted) {
                setResult(RESULT_CANCELED)
                resultAlreadyCommitted = true
            }
            val token = launchSessionToken
            launchSessionToken = null
            ExternalLaunchSessionRegistry.release(token)
            val releaseDeferred = if (isSessionViewModelInitialized()) {
                sessionViewModel.releaseImmediatelyForPreemption()
            } else {
                CompletableDeferred(Unit)
            }
            val finishAction = {
                if (!isFinishing && !isDestroyed) {
                    if (isInPictureInPictureMode) finishAndRemoveTask() else finish()
                }
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                finishAction()
            } else {
                runOnUiThread(finishAction)
            }
            return releaseDeferred
        }
        return super.preemptForNewHost()
    }

    private fun commitExternalResultIfNeeded(completedNormally: Boolean) {
        if (resultAlreadyCommitted) return
        resultAlreadyCommitted = true
        if (!returnResultEnabled) return

        val (posMs, durMs, engineCompleted) = if (isSessionViewModelInitialized()) {
            sessionViewModel.snapshotExitTelemetry()
        } else {
            Triple(0L, 0L, false)
        }
        val resultIntent = buildExternalPlaybackResultIntent(
            sanitizedUri = lastActiveSanitizedUri,
            positionMs = posMs,
            durationMs = durMs,
            completed = completedNormally || engineCompleted,
        )
        setResult(RESULT_OK, resultIntent)
    }

    override fun onDestroy() {
        parseJob?.cancel()
        if (isFinishing && !isChangingConfigurations) {
            val token = launchSessionToken
            launchSessionToken = null
            ExternalLaunchSessionRegistry.release(token)
        }
        super.onDestroy()
    }

    @Composable
    override fun AdditionalHostOverlay(isTv: Boolean) {
        val pending = pendingConfirmationState.value ?: return
        val hostView = LocalView.current
        DisposableEffect(hostView) {
            val root = hostView.rootView
            val prevFilter = root.filterTouchesWhenObscured
            root.filterTouchesWhenObscured = true
            onDispose {
                root.filterTouchesWhenObscured = prevFilter
            }
        }

        var confirmArmed by remember(pending) { mutableStateOf(false) }
        var confirming by remember(pending) { mutableStateOf(false) }
        val cancelFocusRequester = remember(pending) { FocusRequester() }
        LaunchedEffect(pending) {
            runCatching { cancelFocusRequester.requestFocus() }
            delay(CONFIRM_ARMING_DELAY_MS)
            confirmArmed = true
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.82f)),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier
                    .padding(24.dp)
                    .widthIn(max = 520.dp),
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 6.dp,
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(
                        text = stringResource(R.string.ext_confirm_saved_source_title, pending.sourceKindLabel),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(
                            R.string.ext_confirm_saved_source_body,
                            pending.connectionName,
                            pending.sanitizedTargetPath,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                    ) {
                        OutlinedButton(
                            modifier = Modifier
                                .focusRequester(cancelFocusRequester)
                                .tvFocusHighlight(),
                            onClick = {
                                pendingConfirmationState.value = null
                                setResult(RESULT_CANCELED)
                                resultAlreadyCommitted = true
                                finish()
                            },
                        ) {
                            Text(stringResource(R.string.ext_confirm_saved_source_cancel))
                        }
                        Button(
                            modifier = Modifier.tvFocusHighlight(),
                            enabled = confirmArmed && !confirming,
                            onClick = {
                                if (!confirmArmed || confirming) return@Button
                                confirming = true
                                lifecycleScope.launch {
                                    val ready = withContext(Dispatchers.IO) { pending.onConfirm() }
                                    if (!isFinishing && !isDestroyed) {
                                        activateValidatedLaunch(ready, forceReload = false)
                                    } else {
                                        ExternalLaunchSessionRegistry.release(ready.launchSessionToken)
                                    }
                                }
                            },
                        ) {
                            Text(stringResource(R.string.ext_confirm_saved_source_allow))
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val CONFIRM_ARMING_DELAY_MS = 500L
        const val RESULT_ACTION_MX = "com.mxtech.intent.result.VIEW"
        const val EXTRA_END_BY = "end_by"
        const val EXTRA_POSITION = "position"
        const val EXTRA_DURATION = "duration"
        const val EXTRA_VLC_POSITION = "extra_position"
        const val EXTRA_VLC_DURATION = "extra_duration"
        const val END_BY_COMPLETION = "playback_completion"
        const val END_BY_USER = "user"

        internal fun buildExternalPlaybackResultIntent(
            sanitizedUri: String?,
            positionMs: Long,
            durationMs: Long,
            completed: Boolean,
        ): Intent = Intent(RESULT_ACTION_MX).apply {
            sanitizedUri?.takeIf { it.isNotBlank() }?.let { raw ->
                runCatching { data = raw.toUri() }
            }
            val safePos = positionMs.coerceAtLeast(0L)
            val safeDur = durationMs.coerceAtLeast(0L)
            putExtra(EXTRA_END_BY, if (completed) END_BY_COMPLETION else END_BY_USER)
            putExtra(EXTRA_POSITION, safePos.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            putExtra(EXTRA_DURATION, safeDur.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            putExtra(EXTRA_VLC_POSITION, safePos)
            putExtra(EXTRA_VLC_DURATION, safeDur)
        }
    }
}
