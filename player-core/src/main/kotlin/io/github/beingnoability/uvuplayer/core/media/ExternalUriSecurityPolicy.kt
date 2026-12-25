package io.github.beingnoability.uvuplayer.core.media

import android.content.Context
import android.net.Uri
import io.github.beingnoability.uvuplayer.core.platform.decodeUrlComponentPreservingPlus
import java.io.File
import java.net.IDN
import java.net.URI

/**
 * 外部拉起与外挂资源统一安全边界：
 * - 拦截指向自身 `content://` Provider（含 `${applicationId}.fileprovider` 诊断导出目录）的权限冒用；
 * - 对 `file://` 先 `canonicalFile` 再比对私有目录/外置专属目录/`/proc`/`/sys`/`/dev` 黑名单，最后校验 `isFile`；
 * - 同目录字幕/旁挂扫描严格约束在规范化父目录内，防止符号链接越狱；
 * - 构造 `mediaKey` / `recordUrl` / `stableRemoteKey` / `logicalPath` 前剥离 `userInfo` / `query` / `fragment`。
 */
object ExternalUriSecurityPolicy {

    private val SYSTEM_FORBIDDEN_PREFIXES = listOf("/proc", "/sys", "/dev")

    /** 收集当前应用在所有存储卷上的私有与专属目录规范前缀（覆盖内部存储、DE 存储与所有外置卷/SD 卡）。 */
    fun collectPrivateDirPrefixes(context: Context): List<String> {
        val prefixes = LinkedHashSet<String>()
        fun addCanonical(file: File?) {
            val path = file?.let { runCatching { it.canonicalPath }.getOrNull() }?.trimEnd('/') ?: return
            if (path.isNotEmpty()) prefixes.add(path)
        }
        addCanonical(runCatching { context.dataDir }.getOrNull())
        addCanonical(runCatching { context.createDeviceProtectedStorageContext()?.dataDir }.getOrNull())
        runCatching { context.getExternalFilesDirs(null) }.getOrNull()?.forEach { dir ->
            addCanonical(dir)
            addCanonical(dir?.parentFile)
        }
        runCatching { context.externalCacheDirs }.getOrNull()?.forEach { dir ->
            addCanonical(dir)
            addCanonical(dir?.parentFile)
        }
        return prefixes.toList()
    }

    /** 纯 JVM 可测试黑名单判定：输入必须已是规范化绝对路径。 */
    fun isForbiddenPrivatePath(
        canonicalPath: String,
        packageName: String,
        privateDirPrefixes: List<String> = emptyList(),
    ): Boolean {
        if (canonicalPath.isBlank() || '\u0000' in canonicalPath) return true
        val normalized = canonicalPath.trimEnd('/').ifEmpty { "/" }

        for (sys in SYSTEM_FORBIDDEN_PREFIXES) {
            if (normalized == sys || normalized.startsWith("$sys/")) return true
        }
        for (rawPrefix in privateDirPrefixes) {
            val prefix = rawPrefix.trimEnd('/')
            if (prefix.isEmpty()) continue
            if (normalized == prefix || normalized.startsWith("$prefix/")) return true
        }
        if (packageName.isNotBlank()) {
            val escapedPkg = Regex.escape(packageName)
            // AUDIT: 显式拦截指向应用私有存储的 /data/data 黑名单前缀（防混淆代理人）
            @android.annotation.SuppressLint("SdCardPath")
            val legacyPrivateDir = "/data/data/$packageName"
            if (normalized == legacyPrivateDir || normalized.startsWith("$legacyPrivateDir/")) {
                return true
            }
            val userAppRegex = Regex("^/data/user(?:_de)?/\\d+/$escapedPkg(?:/|$)")
            if (userAppRegex.containsMatchIn(normalized)) return true
            val externalPkgRegex = Regex("(?i)/Android/(?:data|obb|media)/$escapedPkg(?:/|$)")
            if (externalPkgRegex.containsMatchIn(normalized)) return true
        }
        return false
    }

    /**
     * 校验外部传入的本地文件路径：
     * 严格按 `canonicalFile` → 私有目录黑名单 → `isFile` 顺序执行，所有失败统一返回 `null`。
     */
    fun validateLocalFilePath(
        rawPath: String?,
        packageName: String,
        privateDirPrefixes: List<String>,
    ): File? {
        if (rawPath.isNullOrBlank() || '\u0000' in rawPath) return null
        val canonical = runCatching { File(rawPath).canonicalFile }.getOrNull() ?: return null
        if (isForbiddenPrivatePath(canonical.path, packageName, privateDirPrefixes)) return null
        if (!canonical.isFile) return null
        return canonical
    }

    fun validateLocalFilePath(context: Context, rawPath: String?): File? =
        validateLocalFilePath(
            rawPath = rawPath,
            packageName = context.packageName,
            privateDirPrefixes = collectPrivateDirPrefixes(context),
        )

    /** 校验同目录候选文件（字幕/旁挂弹幕）：必须位于规范化父目录内且非私有目录，防符号链接越狱。 */
    fun validateSiblingFile(
        candidate: File,
        canonicalParentDir: File,
        packageName: String,
        privateDirPrefixes: List<String>,
    ): File? {
        val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        val parentPath = canonicalParentDir.path.trimEnd('/')
        if (parentPath.isEmpty()) return null
        if (!canonical.path.startsWith("$parentPath/")) return null
        if (isForbiddenPrivatePath(canonical.path, packageName, privateDirPrefixes)) return null
        if (!canonical.isFile) return null
        return canonical
    }

    /** 拦截指向本应用自身 ContentProvider（如 `${applicationId}.fileprovider` 诊断目录）的 `content://` URI。 */
    fun isSelfOwnedContentUri(context: Context, uri: Uri): Boolean {
        if (!uri.scheme.equals("content", ignoreCase = true)) return false
        val authority = uri.authority?.substringAfter('@')?.trim().orEmpty()
        if (authority.isEmpty()) return true
        if (authority.equals("${context.packageName}.fileprovider", ignoreCase = true)) return true
        val providerInfo = runCatching {
            context.packageManager.resolveContentProvider(authority, 0)
        }.getOrNull()
        return providerInfo?.packageName == context.packageName
    }

    /** 剥离 URL 中的 `userInfo`、`query` 与 `fragment`（用于 `mediaKey`、`recordUrl`、`stableRemoteKey` 与结果回传）。 */
    fun stripUrlSecrets(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val schemeIdx = trimmed.indexOf("://")
        if (schemeIdx <= 0) {
            return trimmed.substringBefore('?').substringBefore('#')
        }
        val scheme = trimmed.substring(0, schemeIdx).lowercase()
        val withoutQuery = trimmed.substringBefore('?').substringBefore('#')
        val authorityStart = schemeIdx + 3
        val pathStart = withoutQuery.indexOf('/', authorityStart)
        val rawAuthority = if (pathStart >= 0) {
            withoutQuery.substring(authorityStart, pathStart)
        } else {
            withoutQuery.substring(authorityStart)
        }
        val pathPart = if (pathStart >= 0) withoutQuery.substring(pathStart) else ""
        val hostPort = rawAuthority.substringAfterLast('@')
        return "$scheme://$hostPort$pathPart"
    }

    /** 提取脱敏后的末尾 2–3 级解码路径（绝不含主机/IP/凭据/查询参数），供弹幕与评论识别季号与目录上下文。 */
    fun extractExternalLogicalPath(rawUrlOrPath: String): String {
        val clean = stripUrlSecrets(rawUrlOrPath)
        val pathPart = when {
            clean.contains("://") -> {
                val afterScheme = clean.substringAfter("://")
                val slashIdx = afterScheme.indexOf('/')
                if (slashIdx >= 0) afterScheme.substring(slashIdx) else ""
            }
            clean.startsWith("/") -> clean
            else -> ""
        }
        if (pathPart.isBlank()) return ""
        val segments = pathPart.split('/')
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .map { decodeUrlComponentPreservingPlus(it) }
        if (segments.isEmpty()) return ""
        return segments.takeLast(3).joinToString("/")
    }

    /** 严格比较两个网络 URL 的 `(scheme, normalizedHost, effectivePort)` 是否同源。 */
    fun sameOriginSchemeHostPort(urlA: String, urlB: String): Boolean {
        val a = parseOriginTuple(urlA) ?: return false
        val b = parseOriginTuple(urlB) ?: return false
        return a == b
    }

    private data class OriginTuple(
        val scheme: String,
        val host: String,
        val port: Int,
    )

    private fun parseOriginTuple(rawUrl: String): OriginTuple? {
        val parsed = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
        val scheme = parsed.scheme?.lowercase() ?: return null
        val normalizedScheme = when (scheme) {
            "dav", "webdav" -> "http"
            "davs", "webdavs" -> "https"
            "http", "https", "smb" -> scheme
            else -> return null
        }
        val rawHost = parsed.host?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val normalizedHost = runCatching { IDN.toASCII(rawHost).lowercase() }.getOrElse { rawHost.lowercase() }
        val port = parsed.port.takeIf { it > 0 } ?: when (normalizedScheme) {
            "http" -> 80
            "https" -> 443
            "smb" -> 445
            else -> return null
        }
        return OriginTuple(normalizedScheme, normalizedHost, port)
    }
}
