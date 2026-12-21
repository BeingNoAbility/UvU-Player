package io.github.beingnoability.uvuplayer.ui.local

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

fun discoverDirectStorageRoots(): List<Pair<String, String>> {
    val candidates = linkedMapOf<String, String>()
    runCatching {
        Environment.getExternalStorageDirectory()?.let { ext ->
            if (ext.isDirectory) candidates[ext.absolutePath] = "内部共享存储 (${ext.absolutePath})"
        }
    }
    listOf(
        "/storage/emulated/0" to "内部共享存储 (/storage/emulated/0)",
        "/storage/emulated/0/Movies" to "Movies 目录",
        "/storage/emulated/0/Download" to "Download 目录",
    ).forEach { (path, label) ->
        val f = File(path)
        if (f.isDirectory && path !in candidates) candidates[path] = label
    }
    runCatching {
        File("/storage").listFiles()?.forEach { child ->
            if (child.isDirectory && child.name !in setOf("self", "emulated") && child.canRead()) {
                candidates[child.absolutePath] = "外接存储 (${child.name})"
            }
        }
    }
    return candidates.entries.map { it.key to it.value }
}

fun hasStorageReadPermission(context: Context): Boolean {
    val perm = if (Build.VERSION.SDK_INT >= 33) {
        android.Manifest.permission.READ_MEDIA_VIDEO
    } else {
        android.Manifest.permission.READ_EXTERNAL_STORAGE
    }
    return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
}

fun requiredStoragePermissionName(): String =
    if (Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_VIDEO
    else android.Manifest.permission.READ_EXTERNAL_STORAGE

/**
 * 无 DocumentsUI 的 TV / 定制 ROM 本地目录回退对话框：
 * 允许请求媒体读取权限并直接选常见路径或手动填写文件夹绝对路径（如 U 盘挂载点）。
 */
@Composable
fun DirectLocalPathDialog(
    reasonMessage: String,
    onConfirmPath: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var inputPath by remember { mutableStateOf("/storage/emulated/0") }
    var hasPerm by remember { mutableStateOf(hasStorageReadPermission(context)) }
    var roots by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    LaunchedEffect(hasPerm) {
        roots = withContext(Dispatchers.IO) { discoverDirectStorageRoots() }
    }
    val confirmFocusRequester = remember { FocusRequester() }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasPerm = granted
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加本地目录") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    reasonMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!hasPerm) {
                    OutlinedButton(
                        onClick = { permLauncher.launch(requiredStoragePermissionName()) },
                        modifier = Modifier.fillMaxWidth().tvFocusHighlight(),
                    ) {
                        Text("授予本地视频读取权限")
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
                    label = { Text("目录路径（如 /storage/emulated/0/Movies）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            val trimmed = inputPath.trim()
                            if (trimmed.startsWith("/")) onConfirmPath(trimmed)
                        },
                    ),
                    downFocusRequester = confirmFocusRequester,
                    modifier = Modifier.fillMaxWidth(),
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
                    Text("确定")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text("取消")
            }
        },
    )
}
