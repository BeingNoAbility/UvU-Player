package io.github.beingnoability.uvuplayer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.domain.SettingsRepository
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.launch

@Composable
fun SettingsLoadingScreen() {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator()
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.ui_settings_loading))
        }
    }
}

@Composable
fun SettingsLoadErrorScreen(
    message: String,
    onRetry: () -> Unit,
    onUseDefaults: (() -> Unit)? = null,
    title: String = stringResource(R.string.ui_settings_load_error_title),
    recoveryHint: String = stringResource(R.string.ui_settings_load_error_hint),
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = message,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = recoveryHint,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            Button(onClick = onRetry, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.ui_action_retry))
            }
            if (onUseDefaults != null) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onUseDefaults, modifier = Modifier.tvFocusHighlight()) {
                    Text(stringResource(R.string.ui_settings_use_defaults))
                }
            }
        }
    }
}

@Composable
fun SettingsWriteFailureDialog(repository: SettingsRepository) {
    val failure by repository.writeFailure.collectAsState()
    val current = failure ?: return
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = { scope.launch { repository.dismissWriteFailure() } },
        title = { Text(stringResource(R.string.ui_settings_save_failed_title)) },
        text = { Text(current.message) },
        confirmButton = {
            if (current.retryAvailable) {
                TextButton(onClick = { scope.launch { repository.retryLastUpdate() } }) {
                    Text(stringResource(R.string.ui_action_retry))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { scope.launch { repository.dismissWriteFailure() } }) {
                Text(stringResource(R.string.ui_action_close))
            }
        },
    )
}
