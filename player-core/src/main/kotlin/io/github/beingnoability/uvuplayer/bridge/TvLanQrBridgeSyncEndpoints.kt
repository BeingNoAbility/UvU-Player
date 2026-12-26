package io.github.beingnoability.uvuplayer.bridge

import io.github.beingnoability.uvuplayer.backup.minBackupPassphraseLength
import io.github.beingnoability.uvuplayer.backup.webdav.DEFAULT_SYNC_REMOTE_DIRECTORY
import io.github.beingnoability.uvuplayer.backup.webdav.DEFAULT_SYNC_REMOTE_FILE_NAME
import io.github.beingnoability.uvuplayer.backup.webdav.SyncConnectionTestResult
import io.github.beingnoability.uvuplayer.backup.webdav.WebDavSyncConfig
import io.github.beingnoability.uvuplayer.backup.webdav.validateAndNormalizeSyncTarget
import io.github.beingnoability.uvuplayer.core.security.redactSensitiveText
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

internal interface TvBridgeSyncResponder {
    fun writeJson(statusCode: Int, jsonBody: String)
    fun writeCompletedAndClose(action: String, bodyJson: String)
}

/**
 * TV 扫码桥「WebDAV 云同步配置」独立路由与离线伴侣页签注入（沿用 128-bit Token + 6 位 PIN + RFC1918 + `no-store`，
 * 拆出独立文件防止 `TvLanQrBridgeServer.kt` 触及单文件行数上限）。
 */
internal object TvLanQrBridgeSyncEndpoints {
    const val PATH_SYNC_TEST: String = "/api/sync/test"
    const val PATH_SYNC_SAVE: String = "/api/sync/save"
    const val ACTION_SYNC_SAVED: String = "webdav_sync_saved"

    private val json = Json { ignoreUnknownKeys = true }
    private val mapSerializer = MapSerializer(String.serializer(), String.serializer())

    private data class LocalizedText(val en: String, val zh: String)

    private val syncI18nEntries: Map<String, LocalizedText> = linkedMapOf(
        "tabSync" to LocalizedText(
            en = "Cloud Sync",
            zh = "云同步",
        ),
        "syncTitle" to LocalizedText(
            en = "WebDAV Encrypted Cloud Sync (Independent)",
            zh = "WebDAV 加密云同步（独立于媒体源）",
        ),
        "syncNotice" to LocalizedText(
            en = "Independent from read-only media sources — UvU-Player never writes to your media sources.",
            zh = "独立于只读媒体源 — UvU-Player 绝不会修改或在您的媒体源中创建文件。",
        ),
        "syncUrl" to LocalizedText(
            en = "WebDAV Sync URL (https:// recommended)",
            zh = "WebDAV 同步地址（推荐 https://）",
        ),
        "syncAllowCleartext" to LocalizedText(
            en = "Confirm cleartext HTTP transmission",
            zh = "确认使用明文 HTTP 传输",
        ),
        "syncDir" to LocalizedText(
            en = "Remote Directory (max depth 4)",
            zh = "远端目录（最多 4 层）",
        ),
        "syncFile" to LocalizedText(
            en = "Snapshot File Name (.uvubak)",
            zh = "快照文件名（须以 .uvubak 结尾）",
        ),
        "syncPassphrase" to LocalizedText(
            en = "Backup Passphrase (optional, saved in TV Keystore if checked)",
            zh = "备份加密口令（可选，勾选后仅保存在电视 Keystore）",
        ),
        "syncRememberPass" to LocalizedText(
            en = "Remember backup passphrase on TV",
            zh = "在电视端记住备份加密口令",
        ),
        "syncIncSec" to LocalizedText(
            en = "Include media source passwords & plugin tokens",
            zh = "快照包含媒体源密码与插件令牌",
        ),
        "syncSaved" to LocalizedText(
            en = "WebDAV cloud sync config saved to TV! Bridge closed.",
            zh = "WebDAV 云同步配置已保存到电视，临时桥已自动关闭。",
        ),
    )

    private val syncTabButtonHtml: String =
        """<button class="tab" data-tab="sync" data-i18n="tabSync">Cloud Sync</button>"""

    private val syncPaneHtml: String = """
  <div class="card hide" id="pane-sync">
    <h3 style="margin-top:0" data-i18n="syncTitle">WebDAV Encrypted Cloud Sync (Independent)</h3>
    <p style="margin-top:0;color:var(--mut);font-size:13px" data-i18n="syncNotice">Independent from read-only media sources — UvU-Player never writes to your media sources.</p>
    <label data-i18n="syncUrl">WebDAV Sync URL (https:// recommended)</label>
    <input id="sync-url" type="text" placeholder="https://dav.example.com/dav"/>
    <div class="msg err hide" id="sync-http-warn" data-i18n="httpWarn">Warning: plain http:// transmits passwords unencrypted. Use only on a trusted LAN.</div>
    <label class="chk hide" id="sync-http-confirm-wrap"><input id="sync-allow-http" type="checkbox"/><span data-i18n="syncAllowCleartext">Confirm cleartext HTTP transmission</span></label>
    <label data-i18n="syncDir">Remote Directory (max depth 4)</label>
    <input id="sync-dir" type="text" value="$DEFAULT_SYNC_REMOTE_DIRECTORY"/>
    <label data-i18n="syncFile">Snapshot File Name (.uvubak)</label>
    <input id="sync-file" type="text" value="$DEFAULT_SYNC_REMOTE_FILE_NAME"/>
    <label data-i18n="userLabel">Username</label>
    <input id="sync-user" type="text"/>
    <label data-i18n="passLabel">Password</label>
    <input id="sync-pass" type="password"/>
    <label class="chk"><input id="sync-tls" type="checkbox"/><span data-i18n="allowTls">Allow self-signed HTTPS certificate</span></label>
    <label class="chk"><input id="sync-inc-sec" type="checkbox" checked/><span data-i18n="syncIncSec">Include media source passwords &amp; plugin tokens</span></label>
    <label class="chk"><input id="sync-rem-pass" type="checkbox"/><span data-i18n="syncRememberPass">Remember backup passphrase on TV</span></label>
    <label data-i18n="syncPassphrase">Backup Passphrase (optional)</label>
    <input id="sync-passphrase" type="password"/>
    <div class="row">
      <button class="btn sec" id="btnSyncTest" data-i18n="btnTest">Test</button>
      <button class="btn" id="btnSyncSave" data-i18n="btnPush">Save to TV</button>
    </div>
    <div class="msg" id="msg-sync"></div>
  </div>
"""

    private val syncScriptSnippet: String by lazy {
        val enJson = json.encodeToString(mapSerializer, syncI18nEntries.mapValues { it.value.en })
        val zhJson = json.encodeToString(mapSerializer, syncI18nEntries.mapValues { it.value.zh })
        """
Object.assign(I18N.en, $enJson);
Object.assign(I18N.zh, $zhJson);
applyLang();
document.querySelectorAll(".tab[data-tab]").forEach(btn => btn.onclick = () => {
  document.querySelectorAll(".tab[data-tab]").forEach(b => b.classList.remove("active"));
  btn.classList.add("active");
  ["source","backup","sync","diag"].forEach(p => {
    const el = document.getElementById("pane-" + p);
    if (el) el.classList.toggle("hide", p !== btn.dataset.tab);
  });
});
document.getElementById("sync-url").oninput = () => {
  const v = (document.getElementById("sync-url").value || "").trim().toLowerCase();
  const isHttp = v.startsWith("http://");
  document.getElementById("sync-http-warn").classList.toggle("hide", !isHttp);
  document.getElementById("sync-http-confirm-wrap").classList.toggle("hide", !isHttp);
  if (!isHttp) document.getElementById("sync-allow-http").checked = false;
};
function collectSyncConfig(){
  const rem = document.getElementById("sync-rem-pass").checked;
  return {
    baseUrl: document.getElementById("sync-url").value,
    remoteDirectory: document.getElementById("sync-dir").value,
    remoteFileName: document.getElementById("sync-file").value,
    username: document.getElementById("sync-user").value,
    password: document.getElementById("sync-pass").value,
    allowCleartext: document.getElementById("sync-allow-http").checked,
    allowInsecureTls: document.getElementById("sync-tls").checked,
    includeSecrets: document.getElementById("sync-inc-sec").checked,
    rememberBackupPassphrase: rem,
    savedBackupPassphrase: rem ? document.getElementById("sync-passphrase").value : ""
  };
}
document.getElementById("btnSyncTest").onclick = async () => {
  const pin = getPin("msg-sync"); if(!pin) return;
  setMsg("msg-sync", t("working"), true);
  const {data} = await postJson("$PATH_SYNC_TEST", pin, collectSyncConfig());
  setMsg("msg-sync", data.message || data.error || String(data.ok), Boolean(data.ok));
};
document.getElementById("btnSyncSave").onclick = async () => {
  const pin = getPin("msg-sync"); if(!pin) return;
  setMsg("msg-sync", t("working"), true);
  const {data} = await postJson("$PATH_SYNC_SAVE", pin, collectSyncConfig());
  setMsg("msg-sync", data.ok ? t("syncSaved") : (data.error || "Failed"), Boolean(data.ok));
};
"""
    }

    /** 在不破坏原有 CSP nonce 与离线结构的前提下，向 TV 伴侣页注入独立「云同步」页签。 */
    fun augmentWebAppHtml(baseHtml: String): String {
        val diagBtnAnchor = """<button class="tab" data-tab="diag" data-i18n="tabDiag">Diagnostics</button>"""
        val diagPaneAnchor = """  <div class="card hide" id="pane-diag">"""
        var out = baseHtml
        if (diagBtnAnchor in out) {
            out = out.replaceFirst(diagBtnAnchor, "$syncTabButtonHtml\n    $diagBtnAnchor")
        }
        if (diagPaneAnchor in out) {
            out = out.replaceFirst(diagPaneAnchor, "$syncPaneHtml\n$diagPaneAnchor")
        }
        val scriptCloseIdx = out.lastIndexOf("</script>")
        if (scriptCloseIdx >= 0) {
            out = out.substring(0, scriptCloseIdx) + "\n" + syncScriptSnippet + "\n" + out.substring(scriptCloseIdx)
        }
        return out
    }

    suspend fun handleSyncAction(
        bodyText: String,
        persist: Boolean,
        callbacks: TvBridgeCallbacks,
        responder: TvBridgeSyncResponder,
    ) {
        val req = runCatching { json.decodeFromString(WebDavSyncPushRequest.serializer(), bodyText) }.getOrNull()
        if (req == null) {
            responder.writeJson(400, """{"ok":false,"error":"Invalid JSON request"}""")
            return
        }
        val validation = validateAndNormalizeSyncTarget(
            baseUrl = req.baseUrl,
            remoteDirectory = req.remoteDirectory.ifBlank { DEFAULT_SYNC_REMOTE_DIRECTORY },
            remoteFileName = req.remoteFileName.ifBlank { DEFAULT_SYNC_REMOTE_FILE_NAME },
            allowCleartext = req.allowCleartext,
        )
        if (!validation.isValid) {
            responder.writeJson(400, errorJson(validation.errorMessage ?: "Invalid WebDAV sync target"))
            return
        }
        if (persist && req.rememberBackupPassphrase) {
            val minLen = minBackupPassphraseLength(req.includeSecrets)
            if (req.savedBackupPassphrase.length < minLen) {
                responder.writeJson(400, errorJson("Saved backup passphrase must be at least $minLen characters"))
                return
            }
        }
        val normalizedUrl = requireNotNull(validation.normalizedBaseUrl)
        val config = WebDavSyncConfig(
            baseUrl = normalizedUrl,
            remoteDirectory = requireNotNull(validation.normalizedDirectory),
            remoteFileName = requireNotNull(validation.normalizedFileName),
            username = req.username.trim(),
            password = req.password,
            rememberBackupPassphrase = req.rememberBackupPassphrase,
            savedBackupPassphrase = if (req.rememberBackupPassphrase) req.savedBackupPassphrase else "",
            allowInsecureTls = req.allowInsecureTls && normalizedUrl.startsWith("https://", ignoreCase = true),
            includeSecrets = req.includeSecrets,
            allowCleartext = req.allowCleartext && normalizedUrl.startsWith("http://", ignoreCase = true),
        )

        if (!persist) {
            val result = callbacks.testWebDavSync(config)
            val (ok, msg) = formatTestResult(result)
            responder.writeJson(200, """{"ok":$ok,"message":${jsonString(redactSensitiveText(msg))}}""")
        } else {
            try {
                callbacks.saveWebDavSync(config)
                responder.writeCompletedAndClose(
                    ACTION_SYNC_SAVED,
                    """{"ok":true,"action":"$ACTION_SYNC_SAVED"}""",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                responder.writeJson(400, errorJson(redactSensitiveText(error.message ?: "Save failed")))
            }
        }
    }

    private fun formatTestResult(result: SyncConnectionTestResult): Pair<Boolean, String> = when (result) {
        is SyncConnectionTestResult.Reachable -> true to if (result.directoryExists) {
            "Reachable (sync directory exists)"
        } else {
            "Reachable (sync directory will be created on first push)"
        }
        is SyncConnectionTestResult.AuthFailed -> false to "Authentication failed"
        is SyncConnectionTestResult.TlsUntrusted -> false to "Certificate not trusted (enable self-signed HTTPS if private server)"
        is SyncConnectionTestResult.Timeout -> false to "Connection timed out (20s)"
        is SyncConnectionTestResult.RedirectRejected -> false to "Redirect rejected (HTTP ${result.statusCode})"
        is SyncConnectionTestResult.NetworkError -> false to (result.detail.ifBlank { "Host unreachable" })
    }

    private fun errorJson(message: String): String = """{"ok":false,"error":${jsonString(message)}}"""

    private fun jsonString(value: String): String = json.encodeToString(String.serializer(), value)

    @Serializable
    private data class WebDavSyncPushRequest(
        val baseUrl: String = "",
        val remoteDirectory: String = DEFAULT_SYNC_REMOTE_DIRECTORY,
        val remoteFileName: String = DEFAULT_SYNC_REMOTE_FILE_NAME,
        val username: String = "",
        val password: String = "",
        val allowCleartext: Boolean = false,
        val rememberBackupPassphrase: Boolean = false,
        val savedBackupPassphrase: String = "",
        val allowInsecureTls: Boolean = false,
        val includeSecrets: Boolean = true,
    )
}
