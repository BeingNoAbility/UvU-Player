package io.github.beingnoability.uvuplayer.webdav

import android.content.Context
import io.github.beingnoability.uvuplayer.core.R
import io.github.beingnoability.uvuplayer.core.platform.localizedStringOrFallback
import io.ktor.http.URLProtocol
import io.ktor.http.Url

internal data class WebDavUrlValidation(
    val normalizedUrl: String? = null,
    val errorMessage: String? = null,
    val requiresCleartextConfirmation: Boolean = false,
) {
    val isValid: Boolean get() = normalizedUrl != null
}

/** WebDAV 端点只接受带主机的 HTTP(S)，凭据必须走独立字段。 */
internal fun validateWebDavBaseUrl(value: String): WebDavUrlValidation =
    validateWebDavBaseUrlInternal(value) { _, fallback -> fallback }

internal fun validateWebDavBaseUrl(context: Context, value: String): WebDavUrlValidation =
    validateWebDavBaseUrlInternal(value) { resId, fallback -> context.localizedStringOrFallback(resId, fallback) }

private inline fun validateWebDavBaseUrlInternal(
    value: String,
    str: (resId: Int, fallback: String) -> String,
): WebDavUrlValidation {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) {
        return WebDavUrlValidation(errorMessage = str(R.string.player_err_webdav_url_empty, "Enter server address"))
    }

    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) {
        return WebDavUrlValidation(
            errorMessage = str(R.string.player_err_webdav_url_scheme, "Server address must start with http:// or https://"),
        )
    }
    val rawScheme = trimmed.substring(0, schemeEnd)
    if (!rawScheme.equals("http", ignoreCase = true) && !rawScheme.equals("https", ignoreCase = true)) {
        return WebDavUrlValidation(
            errorMessage = str(R.string.player_err_webdav_url_scheme, "Server address must start with http:// or https://"),
        )
    }
    val authorityStart = schemeEnd + 3
    val authorityEnd = sequenceOf(
        trimmed.indexOf('/', authorityStart),
        trimmed.indexOf('?', authorityStart),
        trimmed.indexOf('#', authorityStart),
    ).filter { it >= 0 }.minOrNull() ?: trimmed.length
    if (authorityStart == authorityEnd) {
        return WebDavUrlValidation(
            errorMessage = str(R.string.player_err_webdav_url_missing_host, "Server address is missing a host or IP"),
        )
    }

    val parsed = runCatching { Url(trimmed) }.getOrNull()
        ?: return WebDavUrlValidation(
            errorMessage = str(R.string.player_err_webdav_url_invalid, "Invalid server address format"),
        )
    val protocol = parsed.protocolOrNull
    if (protocol != URLProtocol.HTTP && protocol != URLProtocol.HTTPS) {
        return WebDavUrlValidation(
            errorMessage = str(R.string.player_err_webdav_url_scheme, "Server address must start with http:// or https://"),
        )
    }
    if (parsed.host.isBlank()) {
        return WebDavUrlValidation(
            errorMessage = str(R.string.player_err_webdav_url_missing_host, "Server address is missing a host or IP"),
        )
    }
    if (parsed.user != null || parsed.password != null) {
        return WebDavUrlValidation(
            errorMessage = str(
                R.string.player_err_webdav_url_userinfo,
                "URL cannot contain user:password@; use the credential fields below",
            ),
        )
    }
    if (parsed.encodedQuery.isNotEmpty() || parsed.trailingQuery || '#' in trimmed) {
        return WebDavUrlValidation(
            errorMessage = str(
                R.string.player_err_webdav_url_query_fragment,
                "Server address cannot contain query parameters or fragments",
            ),
        )
    }

    return WebDavUrlValidation(
        normalizedUrl = trimmed.trimEnd('/'),
        requiresCleartextConfirmation = protocol == URLProtocol.HTTP,
    )
}
