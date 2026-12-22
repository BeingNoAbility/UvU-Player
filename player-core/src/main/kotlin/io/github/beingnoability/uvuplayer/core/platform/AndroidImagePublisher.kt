package io.github.beingnoability.uvuplayer.core.platform

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import io.github.beingnoability.uvuplayer.core.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/** 将已完成的图片发布到系统相册；Android 10+ 走 MediaStore，旧版写应用外部图片目录。 */
suspend fun publishAndroidImage(
    context: Context,
    displayName: String,
    mimeType: String,
    inputProvider: () -> InputStream,
): String = withContext(Dispatchers.IO) {
    require(displayName.isNotBlank() && '/' !in displayName && '\\' !in displayName) {
        context.localizedStringOrFallback(R.string.player_err_image_invalid_name, "Invalid image file name")
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        publishToMediaStore(context, displayName, mimeType, inputProvider)
    } else {
        publishToLegacyPictures(context, displayName, mimeType, inputProvider)
    }
}

private fun publishToMediaStore(
    context: Context,
    displayName: String,
    mimeType: String,
    inputProvider: () -> InputStream,
): String {
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
        put(MediaStore.Images.Media.MIME_TYPE, mimeType)
        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/UvU-Player")
        put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        ?: error(context.localizedStringOrFallback(R.string.player_err_image_create_gallery, "Failed to create image in system gallery"))
    try {
        resolver.openOutputStream(uri, "w")?.use { output ->
            inputProvider().use { input ->
                check(input.copyTo(output) > 0L) {
                    context.localizedStringOrFallback(R.string.player_err_image_empty, "Image content is empty")
                }
            }
        } ?: error(context.localizedStringOrFallback(R.string.player_err_image_write_gallery, "Failed to write to system gallery"))
        check(resolver.update(uri, ContentValues().apply {
            put(MediaStore.Images.Media.IS_PENDING, 0)
        }, null, null) > 0) {
            context.localizedStringOrFallback(R.string.player_err_image_publish_gallery, "Failed to publish image to system gallery")
        }
        return context.localizedStringOrFallback(
            R.string.player_screenshot_gallery_path,
            "Pictures/UvU-Player/$displayName",
            displayName,
        )
    } catch (error: Throwable) {
        resolver.delete(uri, null, null)
        throw error
    }
}

private fun publishToLegacyPictures(
    context: Context,
    displayName: String,
    mimeType: String,
    inputProvider: () -> InputStream,
): String {
    val directory = File(
        context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir,
        "UvU-Player",
    ).apply {
        check(exists() || mkdirs()) {
            context.localizedStringOrFallback(R.string.player_err_image_create_dir, "Failed to create image directory")
        }
    }
    val destination = File(directory, displayName)
    val part = File(directory, ".$displayName.part")
    try {
        inputProvider().use { input ->
            part.outputStream().use { output ->
                check(input.copyTo(output) > 0L) {
                    context.localizedStringOrFallback(R.string.player_err_image_empty, "Image content is empty")
                }
            }
        }
        check(part.length() > 0L) {
            context.localizedStringOrFallback(R.string.player_err_image_empty, "Image content is empty")
        }
        if (destination.exists() && !destination.delete()) {
            error(context.localizedStringOrFallback(R.string.player_err_image_replace_existing, "Failed to replace existing image"))
        }
        if (!part.renameTo(destination)) {
            part.copyTo(destination, overwrite = true)
            check(part.delete()) {
                context.localizedStringOrFallback(R.string.player_err_image_cleanup_temp, "Failed to clean up temporary image file")
            }
        }
        MediaScannerConnection.scanFile(
            context,
            arrayOf(destination.absolutePath),
            arrayOf(mimeType),
            null,
        )
        return destination.absolutePath
    } finally {
        part.delete()
    }
}
