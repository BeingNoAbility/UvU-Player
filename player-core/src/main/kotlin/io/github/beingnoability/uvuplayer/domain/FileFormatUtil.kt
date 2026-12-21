package io.github.beingnoability.uvuplayer.domain

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 文件大小/时间格式化工具。 */
object FileFormatUtil {

    private val localDateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "--"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var size = bytes.toDouble()
        var i = 0
        while (size >= 1024.0 && i < units.lastIndex) { size /= 1024.0; i++ }
        return if (i == 0) "${bytes} B" else "%.1f %s".format(size, units[i])
    }

    /** 本地时区 yyyy-MM-dd（东八区凌晨记录不再显示前一天）。 */
    fun formatDate(epochMillis: Long): String =
        if (epochMillis <= 0L) "" else localDateFormat.format(
            Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).toLocalDate(),
        )
}
