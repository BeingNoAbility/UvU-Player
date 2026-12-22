package io.github.beingnoability.uvuplayer.ui.settings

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.beingnoability.uvuplayer.platform.rememberIsTvDevice
import io.github.beingnoability.uvuplayer.ui.AppBackHandler
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingCard
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingDivider
import io.github.beingnoability.uvuplayer.ui.theme.UvUDesignTokens
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val SOURCE_REPO_URL = "https://github.com/BeingNoAbility/UvU-Player"
private const val UPSTREAM_REPO_URL = "https://github.com/weiyongzenqi/UnU-Player"

/** 极简独立「关于与开源致谢」路由页面（承载 GPLv3 与 10 库声明 LazyColumn）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    isTv: Boolean = rememberIsTvDevice(),
    onBack: () -> Unit,
) {
    val spacing = UvUDesignTokens.spacing
    val backFocusRequester = remember { FocusRequester() }

    LaunchedEffect(isTv) {
        if (isTv) {
            withFrameNanos { }
            runCatching { backFocusRequester.requestFocus() }
        }
    }

    AppBackHandler(onBack = onBack)

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                title = { Text("关于 UvU-Player") },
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
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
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
            aboutItems()
        }
    }
}

fun LazyListScope.aboutItems() {
    item(key = "about_header") {
        UvUSettingCard {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Text("UvU-Player", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(4.dp))
                Text(
                    "纯净 Android / Android TV 媒体播放器，支持插件化扩展。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            UvUSettingDivider()
            LicenseSection()
        }
    }

    item(key = "about_libs_title") {
        Text(
            "开源依赖与致谢",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp, top = 4.dp),
        )
    }

    ABOUT_LIBRARIES.forEach { lib ->
        item(key = "lib_${lib.name}") {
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
        Text("开源许可", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            "本项目源代码以 GNU General Public License v3（GPLv3）发布。点击查看许可证全文。",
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
            "Copyright (C) 2026 BeingNoAbility · 衍生自 UnU-Player（Copyright (C) 2026 weiyongzenqi）",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "上游项目：$UPSTREAM_REPO_URL",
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
            "二进制发行版包含基于 GPL 的组件（mpv / FFmpeg），组合作品整体受 GPLv3 约束并随包附带许可证副本。",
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
    val name: String,
    val license: String,
    val description: String,
    val url: String,
)

private val ABOUT_LIBRARIES = listOf(
    OpenSourceLibrary("UnU-Player (上游项目)", "GPL-3.0", "本项目衍生来源与早期架构（weiyongzenqi）", UPSTREAM_REPO_URL),
    OpenSourceLibrary("AndroidX Media3 (ExoPlayer)", "Apache-2.0", "Android / TV 零拷贝硬件视频播放主内核", "https://github.com/androidx/media"),
    OpenSourceLibrary("libdovi (dovi_tool)", "MIT", "Dolby Vision Profile 7 → 8.1 实时 RPU 转换库", "https://github.com/quietvoid/dovi_tool"),
    OpenSourceLibrary("mpv", "GPL-2.0-or-later", "媒体播放器兼容内核与 libass 渲染库 (mpv 0.42 / libass 0.17.5)", "https://github.com/mpv-player/mpv"),
    OpenSourceLibrary("FFmpeg", "LGPL-2.1+ / GPL-2.0+", "音视频解码 (FFmpeg 9.0.2，随 libmpv 引入)", "https://ffmpeg.org/"),
    OpenSourceLibrary("Mbed TLS", "Apache-2.0", "TLS 安全库 (随 libmpv-android 构建引入)", "https://github.com/Mbed-TLS/mbedtls"),
    OpenSourceLibrary("libmpv-android", "GPL-3.0", "Android 端 libmpv 预编译依赖 (Maven Central)", "https://github.com/jarnedemeulemeester/libmpv-android"),
    OpenSourceLibrary("Kotlin / Coroutines", "Apache-2.0", "编程语言与协程库", "https://kotlinlang.org/"),
    OpenSourceLibrary("Compose / Material 3", "Apache-2.0", "声明式 UI 与 Material 3 设计组件", "https://developer.android.com/jetpack/compose"),
    OpenSourceLibrary("Ktor / OkHttp", "Apache-2.0", "HTTP / WebDAV 客户端网络栈", "https://ktor.io/"),
    OpenSourceLibrary("SMBJ", "Apache-2.0", "Android SMB2/SMB3 客户端库", "https://github.com/hierynomus/smbj"),
    OpenSourceLibrary("SQLDelight", "Apache-2.0", "类型安全 SQLite 持久化框架", "https://github.com/cashapp/sqldelight"),
    OpenSourceLibrary("RE2/J", "Go License", "线性时间正则匹配引擎", "https://github.com/google/re2j"),
)

@Composable
private fun OpenSourceLibraryRow(lib: OpenSourceLibrary) {
    val isTv = rememberIsTvDevice()
    val uriHandler = LocalUriHandler.current
    var dialogAssets by remember { mutableStateOf<Pair<String, List<String>>?>(null) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusHighlight()
            .clickable(role = Role.Button) {
                dialogAssets = lib.name to licenseAssetList(lib.license)
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(lib.name, style = MaterialTheme.typography.titleSmall)
            Text(
                lib.license,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Text(
            lib.description,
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
        LicenseTextDialog(title = "$title · 开源许可证", assetNames = assets, onDismiss = { dialogAssets = null })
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
    var text by remember(assetNames) { mutableStateOf("加载中…") }
    LaunchedEffect(assetNames) {
        text = withContext(Dispatchers.IO) {
            assetNames.joinToString("\n\n----------------------------------------\n\n") { name ->
                runCatching {
                    context.assets.open("licenses/$name").bufferedReader().use { it.readText() }
                }.getOrDefault("无法读取许可证文件: $name")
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
                Text("关闭")
            }
        },
    )
}
