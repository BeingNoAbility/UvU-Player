package io.github.beingnoability.uvuplayer.core.media

import android.content.Context
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.github.beingnoability.uvuplayer.spi.R

/** 连接连通性诊断结果（供添加/编辑 WebDAV 与 SMB 表单实测并分类提示）。 */
public sealed interface ConnectionTestResult {
    public data object Success : ConnectionTestResult
    public data class TlsUntrusted(val detail: String? = null) : ConnectionTestResult
    public data class AuthFailed(val detail: String? = null) : ConnectionTestResult
    public data class Unreachable(val detail: String? = null) : ConnectionTestResult
}

public fun ConnectionTestResult.toDisplayMessage(
    context: Context,
    isWebDavHttps: Boolean = false,
): String = when (this) {
    ConnectionTestResult.Success -> context.localizedStringOrFallback(
        R.string.spi_conn_test_success,
        toDisplayMessage(isWebDavHttps),
    )
    is ConnectionTestResult.TlsUntrusted -> if (isWebDavHttps) {
        context.localizedStringOrFallback(
            R.string.spi_conn_test_tls_untrusted_webdav,
            toDisplayMessage(true),
        )
    } else {
        context.localizedStringOrFallback(
            R.string.spi_conn_test_tls_untrusted,
            toDisplayMessage(false),
        )
    }
    is ConnectionTestResult.AuthFailed -> detail?.takeIf { it.isNotBlank() }
        ?: context.localizedStringOrFallback(
            R.string.spi_conn_test_auth_failed,
            toDisplayMessage(isWebDavHttps),
        )
    is ConnectionTestResult.Unreachable -> detail?.takeIf { it.isNotBlank() }?.let { d ->
        context.localizedStringOrFallback(
            R.string.spi_conn_test_unreachable_detail,
            "Connection failed: $d",
            d,
        )
    } ?: context.localizedStringOrFallback(
        R.string.spi_conn_test_unreachable,
        toDisplayMessage(isWebDavHttps),
    )
}

public fun ConnectionTestResult.toDisplayMessage(isWebDavHttps: Boolean = false): String = when (this) {
    ConnectionTestResult.Success -> "Connection successful"
    is ConnectionTestResult.TlsUntrusted -> if (isWebDavHttps) {
        "Certificate not trusted: if this is a private NAS, enable \"Allow self-signed HTTPS certificates\" above and retry"
    } else {
        "HTTPS certificate verification failed"
    }
    is ConnectionTestResult.AuthFailed -> detail?.takeIf { it.isNotBlank() }
        ?: "Authentication failed: check username, password, or share permissions"
    is ConnectionTestResult.Unreachable -> detail?.takeIf { it.isNotBlank() }?.let { "Connection failed: $it" }
        ?: "Connection failed: check network, host address, or port"
}
