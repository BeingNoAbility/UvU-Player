package io.github.beingnoability.uvuplayer.ui.browser

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.beingnoability.uvuplayer.domain.WebDavConnection
import io.github.beingnoability.uvuplayer.domain.WebDavCustomHeaders
import io.github.beingnoability.uvuplayer.webdav.WebDavUrlValidation
import io.github.beingnoability.uvuplayer.webdav.validateWebDavBaseUrl

internal data class AddWebDavConnectionSubmission(
    val connection: WebDavConnection,
    val allowCleartext: Boolean,
)

/** 添加/编辑 WebDAV 连接表单状态；对齐 SMB 编辑态（留空保持原密码 + 使用空密码）、单连接自签 HTTPS 与每连接自定义请求头。 */
internal class AddWebDavConnectionState private constructor(
    private val connectionId: String,
    initialConnection: WebDavConnection? = null,
) {
    constructor(connectionId: String) : this(connectionId, null)

    constructor(initialConnection: WebDavConnection?) : this(
        initialConnection?.id
            ?: kotlin.random.Random.nextBytes(16).joinToString("") { "%02x".format(it) },
        initialConnection,
    )

    val isEditing: Boolean = initialConnection != null
    private val storedPassword: String = initialConnection?.password.orEmpty()

    var name by mutableStateOf(initialConnection?.name.orEmpty())
    var baseUrl by mutableStateOf(initialConnection?.baseUrl ?: "https://")
    var username by mutableStateOf(initialConnection?.username.orEmpty())
    // 编辑态输入框默认留空（不直接回显明文密码）；留空提交时沿用原密码，勾选「使用空密码」可切换为匿名连接
    var password by mutableStateOf("")
    var useEmptyPassword by mutableStateOf(false)
    // 编辑 URL 协议头时不破坏性抹零，仅在非 https:// 时隐藏控件并在测试/提交时按 isHttps 归一化
    var allowInsecureTls by mutableStateOf(initialConnection?.allowInsecureTls ?: false)
    var customUserAgent by mutableStateOf(
        initialConnection?.customHeaders?.let(WebDavCustomHeaders::extractUserAgent).orEmpty(),
    )
    var extraHeadersText by mutableStateOf(
        initialConnection?.customHeaders?.let(WebDavCustomHeaders::formatExtraHeadersWithoutUserAgent).orEmpty(),
    )

    private val requiresCredentialRecovery = initialConnection?.credentialUnavailable == true

    var pendingCleartextConnection by mutableStateOf<WebDavConnection?>(null)
        private set

    val urlValidation: WebDavUrlValidation
        get() = validateWebDavBaseUrl(baseUrl)

    val customHeadersParse: WebDavCustomHeaders.ParseResult
        get() = WebDavCustomHeaders.buildFromForm(customUserAgent, extraHeadersText)

    val customHeadersError: String?
        get() = customHeadersParse.errorMessage

    val hasCustomHeadersConfigured: Boolean
        get() = customUserAgent.isNotBlank() || extraHeadersText.isNotBlank()

    val isHttpsScheme: Boolean
        get() = baseUrl.trim().startsWith("https://", ignoreCase = true)

    val effectivePassword: String
        get() = when {
            useEmptyPassword -> ""
            password.isNotEmpty() -> password
            isEditing -> storedPassword
            else -> ""
        }

    val effectiveAllowInsecureTls: Boolean
        get() {
            val normalized = urlValidation.normalizedUrl ?: return false
            return normalized.startsWith("https://", ignoreCase = true) && allowInsecureTls
        }

    val canTest: Boolean
        get() = urlValidation.isValid &&
            customHeadersError == null &&
            (!requiresCredentialRecovery || password.isNotEmpty() || useEmptyPassword)

    val canSubmit: Boolean
        get() = name.isNotBlank() && canTest

    /** 构建用于「测试连接」的未入库临时连接草稿（名称可留空）。 */
    fun buildDraftForTest(): WebDavConnection? {
        val validation = urlValidation
        val normalizedUrl = validation.normalizedUrl ?: return null
        val parsedHeaders = customHeadersParse
        if (parsedHeaders.errorMessage != null) return null
        if (requiresCredentialRecovery && password.isEmpty() && !useEmptyPassword) return null
        return WebDavConnection(
            id = connectionId,
            name = name.trim().ifBlank { "WebDAV" },
            baseUrl = normalizedUrl,
            username = username.trim(),
            password = effectivePassword,
            allowInsecureTls = normalizedUrl.startsWith("https://", ignoreCase = true) && allowInsecureTls,
            customHeaders = parsedHeaders.headers,
        )
    }

    /** HTTPS 直接返回提交；HTTP 只进入风险确认状态。 */
    fun requestSubmit(): AddWebDavConnectionSubmission? {
        val validation = urlValidation
        val normalizedUrl = validation.normalizedUrl ?: return null
        val parsedHeaders = customHeadersParse
        if (parsedHeaders.errorMessage != null) return null
        if (name.isBlank()) return null
        if (requiresCredentialRecovery && password.isEmpty() && !useEmptyPassword) return null
        val connection = WebDavConnection(
            id = connectionId,
            name = name.trim(),
            baseUrl = normalizedUrl,
            username = username.trim(),
            password = effectivePassword,
            allowInsecureTls = normalizedUrl.startsWith("https://", ignoreCase = true) && allowInsecureTls,
            customHeaders = parsedHeaders.headers,
        )
        return if (validation.requiresCleartextConfirmation) {
            pendingCleartextConnection = connection
            null
        } else {
            AddWebDavConnectionSubmission(connection, allowCleartext = false)
        }
    }

    fun confirmCleartext(): AddWebDavConnectionSubmission? {
        val connection = pendingCleartextConnection ?: return null
        pendingCleartextConnection = null
        return AddWebDavConnectionSubmission(connection, allowCleartext = true)
    }

    fun returnToForm() {
        pendingCleartextConnection = null
    }
}
