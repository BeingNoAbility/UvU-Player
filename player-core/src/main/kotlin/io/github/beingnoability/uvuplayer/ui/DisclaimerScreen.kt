package io.github.beingnoability.uvuplayer.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun DisclaimerScreen(
    onAgree: () -> Unit,
    onDisagree: () -> Unit,
) {
    val isTv = rememberIsTvDevice()
    val spacing = UvUDesignTokens.spacing
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()
    var remaining by remember { mutableIntStateOf(3) }
    val agreeFocusRequester = remember { FocusRequester() }
    val canAgree = remaining == 0
    LaunchedEffect(Unit) {
        while (remaining > 0) {
            delay(1000L)
            remaining--
        }
    }
    LaunchedEffect(canAgree) {
        // 必须在 Button(enabled = canAgree) 重组变为可聚焦之后再请求焦点，否则会静默失败。
        if (canAgree) {
            runCatching { agreeFocusRequester.requestFocus() }
        }
    }

    val outerModifier = if (isTv) {
        Modifier.fillMaxSize().padding(
            horizontal = spacing.tvOverscanHorizontal,
            vertical = spacing.tvOverscanVertical,
        )
    } else {
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = outerModifier) {
            Column(modifier = Modifier.fillMaxWidth().padding(24.dp)) {
                Text(stringResource(R.string.ui_disclaimer_title), style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.ui_disclaimer_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .then(
                        if (isTv) {
                            Modifier
                                .padding(horizontal = 16.dp)
                                .tvFocusHighlight(shape = UvUShapes.medium)
                                .onPreviewKeyEvent { ev ->
                                    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                    when (ev.key) {
                                        Key.DirectionDown -> if (scrollState.canScrollForward) {
                                            scope.launch { scrollState.animateScrollBy(180f) }
                                            true
                                        } else {
                                            false
                                        }
                                        Key.DirectionUp -> if (scrollState.canScrollBackward) {
                                            scope.launch { scrollState.animateScrollBy(-180f) }
                                            true
                                        } else {
                                            false
                                        }
                                        else -> false
                                    }
                                }
                                .focusable()
                        } else {
                            Modifier
                        },
                    )
                    .verticalScroll(scrollState)
                    .padding(horizontal = if (isTv) 12.dp else 24.dp, vertical = 8.dp),
            ) {
                DisclaimerBody()
                Spacer(Modifier.height(16.dp))
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(24.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onDisagree,
                    modifier = Modifier.tvFocusHighlight(),
                ) { Text(stringResource(R.string.ui_disclaimer_disagree)) }
                Button(
                    onClick = onAgree,
                    enabled = canAgree,
                    modifier = Modifier
                        .width(200.dp)
                        .focusRequester(agreeFocusRequester)
                        .tvFocusHighlight(),
                ) {
                    Text(
                        if (canAgree) {
                            stringResource(R.string.ui_disclaimer_agree)
                        } else {
                            stringResource(R.string.ui_disclaimer_countdown, remaining)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun DisclaimerBody() {
    val body = MaterialTheme.typography.bodyMedium
    Text(stringResource(R.string.ui_disclaimer_intro), style = body)
    Spacer(Modifier.height(12.dp))

    DisclaimerPoint(stringResource(R.string.ui_disclaimer_point_1))
    DisclaimerPoint(stringResource(R.string.ui_disclaimer_point_2))
    DisclaimerPoint(stringResource(R.string.ui_disclaimer_point_3))
    val extensions by PlayerExtensionHost.extensions.collectAsStateWithLifecycle()
    if (extensions.isNotEmpty()) {
        DisclaimerPoint(stringResource(R.string.ui_disclaimer_point_extensions))
    }
    DisclaimerPoint(stringResource(R.string.ui_disclaimer_point_4))
    DisclaimerPoint(stringResource(R.string.ui_disclaimer_point_5))

    Spacer(Modifier.height(12.dp))
    Text(
        stringResource(R.string.ui_disclaimer_footer),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun DisclaimerPoint(text: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text("•  ", style = MaterialTheme.typography.bodyMedium)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}
