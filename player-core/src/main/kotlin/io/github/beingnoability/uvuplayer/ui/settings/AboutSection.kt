package io.github.beingnoability.uvuplayer.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.AppBackHandler
import io.github.beingnoability.uvuplayer.ui.AppBuildInfo
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingCard
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingDivider
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SOURCE_REPO_URL = "https://github.com/BeingNoAbility/UvU-Player"
private const val UPSTREAM_REPO_URL = "https://github.com/weiyongzenqi/UnU-Player"

/** 极简独立「关于与开源致谢」路由页面（承载版本/风味/ABI 信息、GPLv3 与开源依赖声明）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    buildInfo: AppBuildInfo = AppBuildInfo(),
    isTv: Boolean = rememberIsTvDevice(),
    onBack: () -> Unit,
) {
    val spacing = UvUDesignTokens.spacing
    val backFocusRequester = remember { FocusRequester() }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val showMessage: (String) -> Unit = remember(scope, snackbarHostState) {
        { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } }
    }

    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            runCatching { backFocusRequester.requestFocus() }
        }
    }

    AppBackHandler(onBack = onBack)

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.ui_about_title)) },
                windowInsets = if (isTv) WindowInsets(0) else TopAppBarDefaults.windowInsets,
                modifier = if (isTv) {
                    Modifier.padding(
                        start = spacing.tvOverscanHorizontal,
                        end = spacing.tvOverscanHorizontal,
                        top = spacing.tvOverscanVertical,
                    )
                } else {
                    Modifier
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .focusRequester(backFocusRequester)
                            .tvFocusHighlight(),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.ui_action_back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        val contentPadding = if (isTv) {
            PaddingValues(
                start = spacing.tvOverscanHorizontal,
                end = spacing.tvOverscanHorizontal,
                top = 12.dp,
                bottom = spacing.tvOverscanVertical,
            )
        } else {
            PaddingValues(horizontal = 16.dp, vertical = 12.dp)
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = contentPadding,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            aboutItems(buildInfo = buildInfo, showMessage = showMessage)
        }
    }
}

internal fun formatAboutVersionDiagnosticSummary(buildInfo: AppBuildInfo): String = buildString {
    val ver = buildInfo.versionName.ifBlank { "dev" }
    append("UvU-Player $ver")
    if (buildInfo.versionCode > 0) append(" (${buildInfo.versionCode})")
    append("\nFlavor: ${buildInfo.flavor}")
    if (buildInfo.primaryAbi.isNotBlank()) append("\nABI: ${buildInfo.primaryAbi}")
    append("\nSystem: ${buildInfo.androidVersion}")
    val device = listOf(Build.MANUFACTURER, Build.MODEL)
        .filter { !it.isNullOrBlank() }
        .joinToString(" ")
    if (device.isNotBlank()) append("\nDevice: $device")
}

fun LazyListScope.aboutItems(
    buildInfo: AppBuildInfo = AppBuildInfo(),
    showMessage: (String) -> Unit = {},
) {
    item(key = "about_header") {
        val context = LocalContext.current
        val ver = buildInfo.versionName.ifBlank { "dev" }
        val versionPrefix = stringResource(R.string.ui_about_version_prefix, ver)
        val flavorLabel = stringResource(
            if (buildInfo.flavor == "pure") R.string.ui_about_flavor_pure else R.string.ui_about_flavor_full,
        )
        val versionLine = buildString {
            append(versionPrefix)
            if (buildInfo.versionCode > 0) append(" (${buildInfo.versionCode})")
            append(" · $flavorLabel")
            if (buildInfo.primaryAbi.isNotBlank()) append(" · ${buildInfo.primaryAbi}")
        }
        UvUSettingCard {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Text("UvU-Player", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.ui_about_tagline),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = versionLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = buildInfo.androidVersion,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = {
                        val summary = formatAboutVersionDiagnosticSummary(buildInfo)
                        val copied = runCatching {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("UvU-Player", summary))
                            cm != null
                        }.getOrDefault(false)
                        showMessage(
                            if (copied) {
                                context.localizedStringOrFallback(
                                    R.string.ui_about_copy_success,
                                    "Version and device info copied",
                                )
                            } else {
                                context.localizedStringOrFallback(
                                    R.string.ui_about_copy_failed,
                                    "Copy failed",
                                )
                            },
                        )
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) {
                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.ui_about_copy_info))
                }
            }
            UvUSettingDivider()
            LicenseSection()
        }
    }

    item(key = "about_libs_title") {
        Text(
            stringResource(R.string.ui_about_oss_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp, top = 4.dp),
        )
    }

    ABOUT_LIBRARIES.forEach { lib ->
        item(key = "lib_${lib.id}") {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = UvUShapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                OpenSourceLibraryRow(lib)
            }
        }
    }
}

@Composable
private fun LicenseSection() {
    val uriHandler = LocalUriHandler.current
    var showGpl3 by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(stringResource(R.string.ui_about_license_title), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.ui_about_gpl_tap_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .tvFocusHighlight()
                .clickable(role = Role.Button) { showGpl3 = true }
                .padding(vertical = 4.dp),
        )
        Text(
            SOURCE_REPO_URL,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .tvFocusHighlight()
                .clickable(role = Role.Button) {
                    runCatching { uriHandler.openUri(SOURCE_REPO_URL) }
                }
                .padding(vertical = 4.dp),
        )
        Text(
            stringResource(R.string.ui_about_copyright),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            stringResource(R.string.ui_about_upstream_project, UPSTREAM_REPO_URL),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .tvFocusHighlight()
                .clickable(role = Role.Button) {
                    runCatching { uriHandler.openUri(UPSTREAM_REPO_URL) }
                }
                .padding(vertical = 4.dp),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.ui_about_binary_gpl_notice),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (showGpl3) {
        LicenseTextDialog(
            title = "GNU General Public License v3 (GPLv3)",
            assetNames = listOf("gpl-3.0.txt"),
            onDismiss = { showGpl3 = false },
        )
    }
}

private data class OpenSourceLibrary(
    val id: String,
    val name: String,
    @param:StringRes val nameRes: Int? = null,
    val license: String,
    @param:StringRes val descriptionRes: Int,
    val url: String,
)

private val ABOUT_LIBRARIES = listOf(
    OpenSourceLibrary("unu", "UnU-Player", R.string.ui_about_lib_unu_name, "GPL-3.0", R.string.ui_about_lib_unu_desc, UPSTREAM_REPO_URL),
    OpenSourceLibrary("media3", "AndroidX Media3 (ExoPlayer)", null, "Apache-2.0", R.string.ui_about_lib_media3_desc, "https://github.com/androidx/media"),
    OpenSourceLibrary("libdovi", "libdovi (dovi_tool)", null, "MIT", R.string.ui_about_lib_libdovi_desc, "https://github.com/quietvoid/dovi_tool"),
    OpenSourceLibrary("mpv", "mpv", null, "GPL-2.0-or-later", R.string.ui_about_lib_mpv_desc, "https://github.com/mpv-player/mpv"),
    OpenSourceLibrary("ffmpeg", "FFmpeg", null, "LGPL-2.1+ / GPL-2.0+", R.string.ui_about_lib_ffmpeg_desc, "https://ffmpeg.org/"),
    OpenSourceLibrary("mbedtls", "Mbed TLS", null, "Apache-2.0", R.string.ui_about_lib_mbedtls_desc, "https://github.com/Mbed-TLS/mbedtls"),
    OpenSourceLibrary("libmpv_android", "libmpv-android", null, "GPL-3.0", R.string.ui_about_lib_libmpv_android_desc, "https://github.com/jarnedemeulemeester/libmpv-android"),
    OpenSourceLibrary("kotlin", "Kotlin / Coroutines", null, "Apache-2.0", R.string.ui_about_lib_kotlin_desc, "https://kotlinlang.org/"),
    OpenSourceLibrary("compose", "Compose / Material 3", null, "Apache-2.0", R.string.ui_about_lib_compose_desc, "https://developer.android.com/jetpack/compose"),
    OpenSourceLibrary("ktor", "Ktor / OkHttp", null, "Apache-2.0", R.string.ui_about_lib_ktor_desc, "https://ktor.io/"),
    OpenSourceLibrary("smbj", "SMBJ", null, "Apache-2.0", R.string.ui_about_lib_smbj_desc, "https://github.com/hierynomus/smbj"),
    OpenSourceLibrary("sqldelight", "SQLDelight", null, "Apache-2.0", R.string.ui_about_lib_sqldelight_desc, "https://github.com/cashapp/sqldelight"),
    OpenSourceLibrary("re2j", "RE2/J", null, "Go License", R.string.ui_about_lib_re2j_desc, "https://github.com/google/re2j"),
)

@Composable
private fun OpenSourceLibraryRow(lib: OpenSourceLibrary) {
    val isTv = rememberIsTvDevice()
    val uriHandler = LocalUriHandler.current
    val displayName = lib.nameRes?.let { stringResource(it) } ?: lib.name
    val description = stringResource(lib.descriptionRes)
    var dialogAssets by remember { mutableStateOf<Pair<String, List<String>>?>(null) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusHighlight()
            .clickable(role = Role.Button) {
                dialogAssets = displayName to licenseAssetList(lib.license)
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(displayName, style = MaterialTheme.typography.titleSmall)
            Text(
                lib.license,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Text(
            description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            lib.url,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = if (isTv) {
                // TV 端禁用内嵌 URL 聚焦与点击，避免双层焦点捕获且电视无浏览器场景
                Modifier
            } else {
                Modifier.clickable(role = Role.Button) {
                    runCatching { uriHandler.openUri(lib.url) }
                }
            },
        )
    }
    dialogAssets?.let { (title, assets) ->
        LicenseTextDialog(
            title = stringResource(R.string.ui_about_license_dialog_title, title),
            assetNames = assets,
            onDismiss = { dialogAssets = null },
        )
    }
}

private fun licenseAssetList(license: String): List<String> = when {
    "GPL-3.0" in license -> listOf("gpl-3.0.txt")
    "GPL-2.0" in license && "LGPL" in license -> listOf("lgpl-2.1.txt", "gpl-2.0.txt")
    "GPL-2.0" in license && "MIT" in license -> listOf("mit.txt", "gpl-2.0.txt")
    "GPL-2.0" in license -> listOf("gpl-2.0.txt")
    "MIT" in license -> listOf("mit.txt")
    "Go" in license -> listOf("go-license.txt")
    else -> listOf("apache-2.0.txt")
}

@Composable
private fun LicenseTextDialog(
    title: String,
    assetNames: List<String>,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val loadingText = stringResource(R.string.ui_loading)
    var text by remember(assetNames, loadingText) { mutableStateOf(loadingText) }
    LaunchedEffect(assetNames, context) {
        text = withContext(Dispatchers.IO) {
            assetNames.joinToString("\n\n----------------------------------------\n\n") { name ->
                runCatching {
                    context.assets.open("licenses/$name").bufferedReader().use { it.readText() }
                }.getOrDefault(
                    context.localizedStringOrFallback(
                        R.string.ui_about_license_read_error,
                        "Unable to read license file: $name",
                        name,
                    ),
                )
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(text, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.ui_action_close))
            }
        },
    )
}
