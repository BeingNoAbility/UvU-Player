package io.github.beingnoability.uvuplayer.ui.local

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.TvTextFieldConfig
import io.github.beingnoability.uvuplayer.ui.theme.UvUShapes
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal fun formatStorageVolumeLabel(
    context: Context,
    description: String?,
    isPrimary: Boolean,
    isRemovable: Boolean,
    path: String,
): String {
    val cleanDesc = description?.trim().orEmpty()
    val leaf = File(path).name.ifBlank { path }
    return when {
        isPrimary -> context.localizedStringOrFallback(
            R.string.ui_local_storage_internal,
            "Internal shared storage ($path)",
            path,
        )
        isRemovable -> {
            val title = cleanDesc.ifBlank { leaf }
            context.localizedStringOrFallback(
                R.string.ui_local_storage_usb,
                "USB drive · $title ($path)",
                title,
                path,
            )
        }
        else -> {
            val title = cleanDesc.ifBlank { leaf }
            context.localizedStringOrFallback(
                R.string.ui_local_storage_external,
                "External storage · $title ($path)",
                title,
                path,
            )
        }
    }
}

// Pure-JVM overload retained for existing unit tests; UI always calls formatStorageVolumeLabel(context, ...).
internal fun formatStorageVolumeLabel(
    description: String?,
    isPrimary: Boolean,
    isRemovable: Boolean,
    path: String,
): String {
    val cleanDesc = description?.trim().orEmpty()
    val leaf = File(path).name.ifBlank { path }
    return when {
        isPrimary -> "Internal storage ($path)"
        isRemovable -> {
            val title = cleanDesc.ifBlank { leaf }
            "USB drive · $title ($path)"
        }
        else -> {
            val title = cleanDesc.ifBlank { leaf }
            "External storage · $title ($path)"
        }
    }
}

private fun resolveStorageVolumeDirectory(volume: StorageVolume): File? {
    if (Build.VERSION.SDK_INT >= 30) {
        return runCatching { volume.directory }.getOrNull()
    }
    return runCatching {
        volume.javaClass.getMethod("getPathFile").invoke(volume) as? File
    }.getOrNull() ?: runCatching {
        (volume.javaClass.getMethod("getPath").invoke(volume) as? String)
            ?.takeIf { it.isNotBlank() }
            ?.let(::File)
    }.getOrNull()
}

/**
 * 自动发现本机与 USB OTG 挂载根目录：
 * - 优先通过 [StorageManager.getStorageVolumes]（API 30+ `StorageVolume.directory`，API 26–29 反射兜底）
 *   获取友好卷名（如 `USB 磁盘 · <label>`）并将可移动外接存储置顶展示；
 * - 再补齐标准 `/storage/emulated/0`、Movies、Download 与 `/storage` 子目录定制 TV ROM 挂载点并去重。
 */
fun discoverDirectStorageRoots(context: Context? = null): List<Pair<String, String>> {
    val removableCandidates = linkedMapOf<String, String>()
    val primaryCandidates = linkedMapOf<String, String>()
    val seenCanonical = HashSet<String>()

    fun addCandidate(target: LinkedHashMap<String, String>, dir: File, label: String) {
        val canonical = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
        if (!seenCanonical.add(canonical)) return
        target[dir.absolutePath] = label
    }

    if (context != null) {
        runCatching {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager ?: return@runCatching
            for (volume in sm.storageVolumes) {
                val state = runCatching { volume.state }.getOrNull()
                if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) continue
                val dir = resolveStorageVolumeDirectory(volume) ?: continue
                if (!dir.isDirectory) continue
                val desc = runCatching { volume.getDescription(context) }.getOrNull()
                val label = formatStorageVolumeLabel(
                    context = context,
                    description = desc,
                    isPrimary = volume.isPrimary,
                    isRemovable = volume.isRemovable,
                    path = dir.absolutePath,
                )
                if (volume.isRemovable && !volume.isPrimary) {
                    addCandidate(removableCandidates, dir, label)
                } else {
                    addCandidate(primaryCandidates, dir, label)
                }
            }
        }
    }

    runCatching {
        Environment.getExternalStorageDirectory()?.let { ext ->
            if (ext.isDirectory) {
                val label = context?.localizedStringOrFallback(
                    R.string.ui_local_storage_internal,
                    "Internal shared storage (${ext.absolutePath})",
                    ext.absolutePath,
                ) ?: "Internal shared storage (${ext.absolutePath})"
                addCandidate(primaryCandidates, ext, label)
            }
        }
    }
    val internalDefaultLabel = context?.localizedStringOrFallback(
        R.string.ui_local_storage_internal,
        "Internal shared storage (/storage/emulated/0)",
        "/storage/emulated/0",
    ) ?: "Internal shared storage (/storage/emulated/0)"
    val moviesLabel = context?.localizedStringOrFallback(
        R.string.ui_local_dir_movies,
        "Movies folder",
    ) ?: "Movies folder"
    val downloadLabel = context?.localizedStringOrFallback(
        R.string.ui_local_dir_download,
        "Download folder",
    ) ?: "Download folder"
    listOf(
        "/storage/emulated/0" to internalDefaultLabel,
        "/storage/emulated/0/Movies" to moviesLabel,
        "/storage/emulated/0/Download" to downloadLabel,
    ).forEach { (path, label) ->
        val f = File(path)
        if (f.isDirectory) addCandidate(primaryCandidates, f, label)
    }
    runCatching {
        File("/storage").listFiles()?.forEach { child ->
            if (child.isDirectory && child.name !in setOf("self", "emulated") && child.canRead()) {
                val usbLabel = context?.localizedStringOrFallback(
                    R.string.ui_local_storage_usb,
                    "USB drive · ${child.name} (${child.absolutePath})",
                    child.name,
                    child.absolutePath,
                ) ?: "USB drive · ${child.name} (${child.absolutePath})"
                addCandidate(removableCandidates, child, usbLabel)
            }
        }
    }
    val merged = ArrayList<Pair<String, String>>(removableCandidates.size + primaryCandidates.size)
    removableCandidates.entries.forEach { merged += it.key to it.value }
    primaryCandidates.entries.forEach { merged += it.key to it.value }
    return merged
}

fun isStorageReadPermissionDeclared(context: Context): Boolean {
    val perm = requiredStoragePermissionName()
    val requested = runCatching {
        val info = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        }
        info.requestedPermissions?.toSet().orEmpty()
    }.getOrDefault(emptySet())
    return perm in requested
}

fun hasStorageReadPermission(context: Context): Boolean {
    if (!isStorageReadPermissionDeclared(context)) return false
    val perm = requiredStoragePermissionName()
    return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
}

fun requiredStoragePermissionName(): String =
    if (Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_VIDEO
    else android.Manifest.permission.READ_EXTERNAL_STORAGE

/**
 * 无 DocumentsUI 的 TV / 定制 ROM 本地目录与 USB OTG 对话框：
 * - 自动枚举 `StorageManager.storageVolumes` 并监听 `ACTION_MEDIA_MOUNTED`/`UNMOUNTED` 实时刷新；
 * - Android 13+ 明确提示分区存储下直接路径对同目录外挂字幕/弹幕不可见，并提供一键切换 SAF 目录授权（存在系统文件选择器时）。
 */
@Composable
fun DirectLocalPathDialog(
    reasonMessage: String,
    onConfirmPath: (String) -> Unit,
    onDismiss: () -> Unit,
    onSwitchToSaf: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    var inputPath by remember { mutableStateOf("/storage/emulated/0") }
    val storagePermDeclared = remember(context) { isStorageReadPermissionDeclared(context) }
    var hasPerm by remember { mutableStateOf(hasStorageReadPermission(context)) }
    var mediaRefreshTick by remember { mutableIntStateOf(0) }
    var roots by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    val showAndroid13ScopedWarning = Build.VERSION.SDK_INT >= 33
    val canSwitchToSaf = remember(context) {
        onSwitchToSaf != null && hasOpenDocumentHandler(context) && hasOpenDocumentTreeHandler(context)
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                mediaRefreshTick++
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addDataScheme("file")
        }
        runCatching {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        }
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    LaunchedEffect(context, hasPerm, mediaRefreshTick) {
        roots = withContext(Dispatchers.IO) { discoverDirectStorageRoots(context) }
    }
    val confirmFocusRequester = remember { FocusRequester() }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasPerm = granted
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ui_local_add_dir_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    reasonMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (showAndroid13ScopedWarning) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                        shape = UvUShapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.ui_local_android13_scoped_warning),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            if (canSwitchToSaf && onSwitchToSaf != null) {
                                OutlinedButton(
                                    onClick = onSwitchToSaf,
                                    modifier = Modifier.fillMaxWidth().tvFocusHighlight(),
                                ) {
                                    Text(stringResource(R.string.ui_local_switch_to_saf))
                                }
                            }
                        }
                    }
                }
                if (storagePermDeclared && !hasPerm) {
                    OutlinedButton(
                        onClick = { permLauncher.launch(requiredStoragePermissionName()) },
                        modifier = Modifier.fillMaxWidth().tvFocusHighlight(),
                    ) {
                        Text(stringResource(R.string.ui_local_grant_permission_full))
                    }
                }
                if (roots.isNotEmpty()) {
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp)) {
                        items(roots, key = { it.first }) { (path, label) ->
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .tvFocusHighlight()
                                    .clickable {
                                        inputPath = path
                                        runCatching { confirmFocusRequester.requestFocus() }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
                TvFriendlyOutlinedTextField(
                    value = inputPath,
                    onValueChange = { inputPath = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.ui_local_path_label)) },
                    config = TvTextFieldConfig(
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                val trimmed = inputPath.trim()
                                if (trimmed.startsWith("/")) onConfirmPath(trimmed)
                            },
                        ),
                        downFocusRequester = confirmFocusRequester,
                    ),
                )
                Spacer(Modifier.height(2.dp))
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    enabled = inputPath.trim().startsWith("/"),
                    onClick = { onConfirmPath(inputPath.trim()) },
                    modifier = Modifier
                        .focusRequester(confirmFocusRequester)
                        .tvFocusHighlight(),
                ) {
                    Text(stringResource(R.string.ui_action_ok))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text(stringResource(R.string.ui_action_cancel))
            }
        },
    )
}
