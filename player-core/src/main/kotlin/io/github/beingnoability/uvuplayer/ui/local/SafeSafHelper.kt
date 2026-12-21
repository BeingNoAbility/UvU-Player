package io.github.beingnoability.uvuplayer.ui.local

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher

/** 探测设备是否存在可处理 `ACTION_OPEN_DOCUMENT` 的系统文件选择器（配合 `<queries>` 适配 Android 11+）。 */
fun hasOpenDocumentHandler(context: Context): Boolean = runCatching {
    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
    }
    intent.resolveActivity(context.packageManager) != null
}.getOrDefault(false)

/** 探测设备是否存在可处理 `ACTION_OPEN_DOCUMENT_TREE` 的目录选择器（无 DocumentsUI 的电视返回 false）。 */
fun hasOpenDocumentTreeHandler(context: Context): Boolean = runCatching {
    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
    intent.resolveActivity(context.packageManager) != null
}.getOrDefault(false)

/**
 * 全仓统一的 SAF 安全启动封装：
 * 在缺少 DocumentsUI 的 Android TV 上拦截 ActivityNotFoundException，
 * 避免崩溃并回调友好的引导或本地直读路径回退。
 */
fun safeLaunchDocumentTree(
    launcher: ManagedActivityResultLauncher<Uri?, Uri?>,
    initialUri: Uri? = null,
    onUnavailable: () -> Unit,
) {
    try {
        launcher.launch(initialUri)
    } catch (_: ActivityNotFoundException) {
        onUnavailable()
    } catch (_: SecurityException) {
        onUnavailable()
    }
}

fun safeLaunchOpenDocument(
    launcher: ManagedActivityResultLauncher<Array<String>, Uri?>,
    mimeTypes: Array<String>,
    onUnavailable: () -> Unit,
) {
    try {
        launcher.launch(mimeTypes)
    } catch (_: ActivityNotFoundException) {
        onUnavailable()
    } catch (_: SecurityException) {
        onUnavailable()
    }
}
