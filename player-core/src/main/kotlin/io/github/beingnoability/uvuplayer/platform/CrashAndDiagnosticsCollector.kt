package io.github.beingnoability.uvuplayer.platform

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import io.github.beingnoability.uvuplayer.core.coroutines.runSuspendCatching
import io.github.beingnoability.uvuplayer.core.platform.AppLocaleStore
import io.github.beingnoability.uvuplayer.core.security.redactForPublicDiagnostics
import io.github.beingnoability.uvuplayer.core.security.redactSensitiveText
import io.github.beingnoability.uvuplayer.domain.SettingsRepositoryProvider
import io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost
import io.github.beingnoability.uvuplayer.playback.UvuDatabaseProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 轻量级环形崩溃日志缓存（最多保留 5 份，单份 <= 32 KiB，落盘前全量脱敏，不吞掉系统原始异常处理器）。
 */
object CrashRingBuffer {
    private const val DIR_NAME = "crash_ring"
    private const val MAX_FILES = 5
    private const val MAX_ENTRY_BYTES = 32 * 1024
    private val installed = AtomicBoolean(false)

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { recordCrash(appContext, thread, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    internal fun recordCrash(context: Context, thread: Thread, throwable: Throwable) {
        val dir = crashDir(context)
        if (!dir.exists() && !dir.mkdirs()) return
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val raw = buildString {
            @Suppress("DEPRECATION")
            val threadId = thread.id
            appendLine("Timestamp: $timestamp")
            appendLine("Thread: ${thread.name} (id=$threadId)")
            appendLine("Android: API ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("ABI: ${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}")
            appendLine()
            append(sw.toString())
        }
        val safeBytes = redactSensitiveText(raw).toByteArray(Charsets.UTF_8)
        val bounded = if (safeBytes.size > MAX_ENTRY_BYTES) safeBytes.copyOf(MAX_ENTRY_BYTES) else safeBytes
        File(dir, "crash-$timestamp.txt").writeBytes(bounded)
        pruneOldFiles(dir)
    }

    fun listCrashFiles(context: Context): List<File> {
        val dir = crashDir(context)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("crash-") && it.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
    }

    fun clearAll(context: Context) {
        listCrashFiles(context).forEach { runCatching { it.delete() } }
    }

    private fun crashDir(context: Context): File = File(context.applicationContext.filesDir, DIR_NAME)

    private fun pruneOldFiles(dir: File) {
        val files = dir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("crash-") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        files.drop(MAX_FILES).forEach { runCatching { it.delete() } }
    }
}

/**
 * 脱敏诊断包生成器：
 * - 汇总脱敏设备环境信息 + 崩溃环缓存 + SAF 应用/MPV 日志（<= 2 MiB）+ 本进程近期 logcat；
 * - 全文强制经 [redactSensitiveText] 过滤，绝不携带主机 IP、账号密码、Token 或媒体路径；
 * - 供手机端 `FileProvider` 分享与 TV 扫码桥一键下载共用。
 */
object DiagnosticsBundleBuilder {
    private const val MAX_SAF_LOGS_TOTAL_BYTES = 2 * 1024 * 1024
    private const val MAX_SINGLE_FILE_BYTES = 512 * 1024
    private const val EXPORT_SUBDIR = "diagnostics"

    suspend fun buildZipBytes(
        context: Context,
        versionName: String = "",
        flavor: String = "",
    ): ByteArray = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val out = ByteArrayOutputStream(32 * 1024)
        ZipOutputStream(out).use { zip ->
            writeTextEntry(zip, "device_info.txt", buildDeviceSummary(appContext, versionName, flavor))

            // 1. Redacted crash ring files
            CrashRingBuffer.listCrashFiles(appContext).forEach { file ->
                val text = runCatching {
                    redactForPublicDiagnostics(readBoundedUtf8(file, MAX_SINGLE_FILE_BYTES))
                }.getOrNull() ?: return@forEach
                writeTextEntry(zip, "crash_ring/${file.name}", text)
            }

            // 2. Redacted SAF log files if configured (await settings load first)
            val logDirUri = runSuspendCatching {
                val repo = SettingsRepositoryProvider.get(appContext)
                repo.awaitLoaded()
                repo.state.value.logging.logDirUri
            }.getOrNull()
            if (!logDirUri.isNullOrBlank()) {
                collectSafLogs(appContext, logDirUri, zip)
            }

            // 3. Redacted process logcat tail (best-effort)
            val logcatText = captureRedactedLogcatTail()
            if (logcatText.isNotBlank()) {
                writeTextEntry(zip, "logcat_tail.txt", logcatText)
            }
        }
        out.toByteArray()
    }

    suspend fun createShareIntent(
        context: Context,
        chooserTitle: String,
        versionName: String = "",
        flavor: String = "",
    ): Intent {
        val appContext = context.applicationContext
        val zipBytes = buildZipBytes(appContext, versionName, flavor)
        val exportDir = File(appContext.cacheDir, EXPORT_SUBDIR).apply { mkdirs() }
        // Keep only the latest 3 exported diagnostic zips in cacheDir
        exportDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".zip") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(2)
            ?.forEach { runCatching { it.delete() } }

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val zipFile = File(exportDir, "uvu-diagnostics-$stamp.zip")
        withContext(Dispatchers.IO) { zipFile.writeBytes(zipBytes) }

        val authority = "${appContext.packageName}.fileprovider"
        val contentUri = FileProvider.getUriForFile(appContext, authority, zipFile)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, contentUri)
            putExtra(Intent.EXTRA_SUBJECT, zipFile.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(sendIntent, chooserTitle)
    }

    private fun buildDeviceSummary(
        context: Context,
        versionName: String,
        flavor: String,
    ): String {
        val extensions = PlayerExtensionHost.extensions.value.joinToString(", ") { it.id }.ifBlank { "none" }
        val dbLoc = runCatching { UvuDatabaseProvider.currentLocation(context) }.getOrDefault("unknown")
        val lang = runCatching { AppLocaleStore.get(context).name }.getOrDefault("SYSTEM")
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())
        return redactForPublicDiagnostics(
            buildString {
                appendLine("UvU-Player Redacted Diagnostics")
                appendLine("Generated: $stamp")
                if (versionName.isNotBlank()) appendLine("Version: $versionName")
                if (flavor.isNotBlank()) appendLine("Flavor: $flavor")
                appendLine("Android: API ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
                appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
                appendLine("IsTV: ${runCatching { context.isTvDevice() }.getOrDefault(false)}")
                appendLine("Language: $lang")
                appendLine("DatabaseLocation: $dbLoc")
                appendLine("Extensions: $extensions")
                appendLine("CrashRingCount: ${CrashRingBuffer.listCrashFiles(context).size}")
            },
        )
    }

    private fun collectSafLogs(context: Context, treeUriString: String, zip: ZipOutputStream) {
        val dir = runCatching {
            DocumentFile.fromTreeUri(context, treeUriString.toUri())?.takeIf { it.isDirectory }
        }.getOrNull() ?: return
        var budget = MAX_SAF_LOGS_TOTAL_BYTES
        val files = runCatching { dir.listFiles() }.getOrNull()
            ?.filter { file ->
                val name = file.name.orEmpty()
                file.isFile && (name.startsWith("uvu-app-") || name.startsWith("uvu-mpv-")) && name.endsWith(".txt")
            }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        for (doc in files) {
            if (budget <= 0) break
            val name = doc.name ?: continue
            val cap = minOf(budget, MAX_SINGLE_FILE_BYTES)
            val content = runCatching {
                context.contentResolver.openInputStream(doc.uri)?.use { input ->
                    val tailBytes = readStreamTailBytes(input, knownLength = doc.length(), maxBytes = cap)
                    redactForPublicDiagnostics(String(tailBytes, Charsets.UTF_8))
                }
            }.getOrNull() ?: continue
            budget -= content.toByteArray(Charsets.UTF_8).size
            writeTextEntry(zip, "logs/$name", content)
        }
    }

    /** 读取日志流的尾部最新 [maxBytes] 字节（避免只截到头部最旧日志而丢弃最新崩溃尾部）。 */
    internal fun readStreamTailBytes(
        input: java.io.InputStream,
        knownLength: Long,
        maxBytes: Int,
    ): ByteArray {
        if (maxBytes <= 0) return ByteArray(0)
        if (knownLength > maxBytes.toLong()) {
            var toSkip = knownLength - maxBytes.toLong()
            while (toSkip > 0L) {
                val skipped = input.skip(toSkip)
                if (skipped > 0L) {
                    toSkip -= skipped
                } else {
                    val tmp = ByteArray(minOf(8192L, toSkip).toInt())
                    val n = input.read(tmp)
                    if (n <= 0) break
                    toSkip -= n.toLong()
                }
            }
        }
        val ring = ByteArray(maxBytes)
        var writePos = 0
        var totalWritten = 0L
        val chunk = ByteArray(minOf(16 * 1024, maxBytes))
        while (true) {
            val n = input.read(chunk)
            if (n <= 0) break
            var srcOff = 0
            var left = n
            while (left > 0) {
                val copyLen = minOf(left, maxBytes - writePos)
                System.arraycopy(chunk, srcOff, ring, writePos, copyLen)
                writePos = (writePos + copyLen) % maxBytes
                srcOff += copyLen
                left -= copyLen
                totalWritten += copyLen.toLong()
            }
        }
        if (totalWritten <= maxBytes.toLong()) {
            return ring.copyOf(totalWritten.toInt())
        }
        val ordered = ByteArray(maxBytes)
        val firstPart = maxBytes - writePos
        System.arraycopy(ring, writePos, ordered, 0, firstPart)
        if (writePos > 0) {
            System.arraycopy(ring, 0, ordered, firstPart, writePos)
        }
        return ordered
    }

    private fun captureRedactedLogcatTail(): String = runCatching {
        val process = ProcessBuilder("logcat", "-d", "-v", "time", "-t", "250")
            .redirectErrorStream(true)
            .start()
        val raw = process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            val sb = StringBuilder()
            var lines = 0
            while (lines < 300) {
                val line = reader.readLine() ?: break
                sb.appendLine(line)
                lines++
            }
            sb.toString()
        }
        process.destroy()
        redactForPublicDiagnostics(raw)
    }.getOrDefault("")

    private fun readBoundedUtf8(file: File, maxBytes: Int): String {
        val len = file.length().coerceAtMost(maxBytes.toLong()).toInt().coerceAtLeast(0)
        val buf = ByteArray(len)
        file.inputStream().use { input ->
            var off = 0
            while (off < len) {
                val n = input.read(buf, off, len - off)
                if (n <= 0) break
                off += n
            }
            return String(buf, 0, off, Charsets.UTF_8)
        }
    }

    private fun writeTextEntry(zip: ZipOutputStream, name: String, content: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }
}
