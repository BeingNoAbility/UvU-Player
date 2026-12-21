package io.github.beingnoability.uvuplayer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable

@Composable
fun AppBackHandler(enabled: Boolean = true, onBack: () -> Unit) {
    BackHandler(enabled = enabled, onBack = onBack)
}
