package io.github.beingnoability.uvuplayer.core.media

/** 连接连通性诊断结果（供添加/编辑 WebDAV 与 SMB 表单实测并分类提示）。 */
sealed interface ConnectionTestResult {
    data object Success : ConnectionTestResult
    data class TlsUntrusted(val detail: String? = null) : ConnectionTestResult
    data class AuthFailed(val detail: String? = null) : ConnectionTestResult
    data class Unreachable(val detail: String? = null) : ConnectionTestResult
}

internal fun ConnectionTestResult.toDisplayMessage(isWebDavHttps: Boolean = false): String = when (this) {
    ConnectionTestResult.Success -> "连接成功"
    is ConnectionTestResult.TlsUntrusted -> if (isWebDavHttps) {
        "证书不受信任：若为自建私有 NAS，请开启上方「允许自签 HTTPS 证书」后重试"
    } else {
        "HTTPS 证书校验失败"
    }
    is ConnectionTestResult.AuthFailed -> detail?.takeIf { it.isNotBlank() }
        ?: "认证失败：请检查用户名、密码或共享权限"
    is ConnectionTestResult.Unreachable -> detail?.takeIf { it.isNotBlank() }?.let { "连接失败：$it" }
        ?: "连接失败：请检查网络、主机地址或端口"
}
