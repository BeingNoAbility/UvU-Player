package io.github.beingnoability.uvuplayer.ui.settings

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.beingnoability.uvuplayer.bangumi.BangumiSourcePreset
import io.github.beingnoability.uvuplayer.bangumi.OFFICIAL_BANGUMI_ENDPOINTS
import io.github.beingnoability.uvuplayer.bangumi.parseHttpsBaseUrl
import io.github.beingnoability.uvuplayer.bangumi.validateBangumiCustomEndpoints
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEngineType
import io.github.beingnoability.uvuplayer.danmaku.source.parseDanmakuMatchOrder
import io.github.beingnoability.uvuplayer.extension.normalizePluginNetworkProxyUrl
import io.github.beingnoability.uvuplayer.plugin.AnimePluginSettings
import io.github.beingnoability.uvuplayer.plugin.AnimePluginSettingsStore
import io.github.beingnoability.uvuplayer.plugin.BangumiPluginSourceSettings
import io.github.beingnoability.uvuplayer.ui.components.LocalTvSettingsFirstFocusRequester
import io.github.beingnoability.uvuplayer.ui.components.UvUActionRow
import io.github.beingnoability.uvuplayer.ui.components.UvUAdaptiveSliderRow
import io.github.beingnoability.uvuplayer.ui.components.UvUAdvancedFoldout
import io.github.beingnoability.uvuplayer.ui.components.UvUCollapsibleCard
import io.github.beingnoability.uvuplayer.ui.components.UvUOptionPickerSheetOrDialog
import io.github.beingnoability.uvuplayer.ui.components.UvUPickerOption
import io.github.beingnoability.uvuplayer.ui.components.UvUPickerRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSegmentedOption
import io.github.beingnoability.uvuplayer.ui.components.UvUSegmentedRow
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingCard
import io.github.beingnoability.uvuplayer.ui.components.UvUSettingDivider
import io.github.beingnoability.uvuplayer.ui.components.UvUSwitchRow
import io.github.beingnoability.uvuplayer.ui.components.UvUTextEditDialog
import io.github.beingnoability.uvuplayer.ui.danmakuEngineBriefSummary
import io.github.beingnoability.uvuplayer.ui.danmakuEnginePresentations
import io.github.beingnoability.uvuplayer.ui.theme.TvFriendlyOutlinedTextField
import io.github.beingnoability.uvuplayer.ui.theme.tvFocusHighlight
import kotlinx.coroutines.launch

private const val DEFAULT_TMDB_REGEX = "tmdb(id)?[=-](\\d+)"

@Composable
internal fun AnimePluginSettingsSection(
    settingsStore: AnimePluginSettingsStore,
    isTv: Boolean = false,
    showMessage: (String) -> Unit,
) {
    val state by settingsStore.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val firstFocusRequester = LocalTvSettingsFirstFocusRequester.current

    var cardExpanded by rememberSaveable { mutableStateOf(false) }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var showDandanDialog by remember { mutableStateOf(false) }
    var showTmdbDialog by remember { mutableStateOf(false) }
    var showBangumiPicker by remember { mutableStateOf(false) }
    var showCustomBangumiDialog by remember { mutableStateOf(false) }
    var showNetworkProxyDialog by remember { mutableStateOf(false) }
    var showBlockedKeywordsDialog by remember { mutableStateOf(false) }

    val summaryText = remember(
        isTv,
        state.recognizeAnime,
        state.danmakuEnabled,
        state.portraitCommentsDefaultExpanded,
        state.dandanplayUseProxy,
        state.dandanplayAppId,
    ) {
        if (!state.recognizeAnime) {
            "已关闭 · 纯净离线播放"
        } else {
            val danmakuPart = if (state.danmakuEnabled) "默认开弹幕" else "默认关弹幕"
            if (!isTv) {
                val commentPart = if (state.portraitCommentsDefaultExpanded) "竖屏默认展开评论" else "竖屏默认收起评论"
                "$danmakuPart · $commentPart"
            } else {
                val credPart = when {
                    state.dandanplayUseProxy -> "内置 UnU 网关直连"
                    state.dandanplayAppId.isBlank() -> "未配置弹弹play"
                    else -> "自填弹弹play 凭证"
                }
                "$danmakuPart · $credPart"
            }
        }
    }

    val bodyContent: @Composable () -> Unit = {
        if (isTv) {
            UvUSwitchRow(
                title = "启用弹幕与 Bangumi 评论",
                subtitle = "关闭后播放时不发起弹弹play 或 Bangumi 网络请求",
                checked = state.recognizeAnime,
                onCheckedChange = { checked ->
                    scope.launch { settingsStore.update { it.copy(recognizeAnime = checked) } }
                },
                modifier = if (firstFocusRequester != null) Modifier.focusRequester(firstFocusRequester) else Modifier,
            )
            UvUSettingDivider()
        }

        UvUSwitchRow(
            title = "默认开启弹幕",
            checked = state.danmakuEnabled,
            onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuEnabled = v) } } },
        )
        if (!isTv) {
            UvUSettingDivider()
            UvUSwitchRow(
                title = "竖屏默认展开评论区",
                subtitle = "关闭后手机竖屏起播默认收起评论区，画面居中显示，点击底栏可随时展开",
                checked = state.portraitCommentsDefaultExpanded,
                onCheckedChange = { v ->
                    scope.launch { settingsStore.update { it.copy(portraitCommentsDefaultExpanded = v) } }
                },
            )
        }
        UvUSettingDivider()
        UvUSwitchRow(
            title = "匹配失败自动弹出手动匹配",
            checked = state.danmakuAutoManualMatch,
            onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuAutoManualMatch = v) } } },
        )
        UvUSettingDivider()
        UvUSwitchRow(
            title = "显示匹配方式气泡提醒",
            checked = state.danmakuShowMatchToast,
            onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuShowMatchToast = v) } } },
        )
        UvUSettingDivider()
        UvUAdaptiveSliderRow(
            title = "默认弹幕不透明度",
            valueLabel = "%.0f%%".format(state.danmakuOpacity * 100),
            value = state.danmakuOpacity,
            valueRange = 0.2f..1f,
            onValueChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuOpacity = v) } } },
            isTv = isTv,
        )
        UvUSettingDivider()
        UvUSwitchRow(
            title = "合并重复刷屏弹幕",
            subtitle = "5 秒内相同弹幕自动折叠为「原文 ×N」，高能段落更清晰",
            checked = state.danmakuMergeDuplicates,
            onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuMergeDuplicates = v) } } },
        )
        UvUSettingDivider()
        val effectiveBold = state.danmakuBold ?: isTv
        UvUSwitchRow(
            title = "弹幕粗体显示",
            subtitle = if (state.danmakuBold == null) "当前跟随设备默认（TV 开启 / 手机关闭）" else "已手动指定",
            checked = effectiveBold,
            onCheckedChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuBold = v) } } },
        )
        UvUSettingDivider()
        UvUActionRow(
            title = "屏蔽关键词",
            subtitle = if (state.danmakuBlockedKeywords.isEmpty()) {
                "未设置（支持逗号分隔，忽略大小写过滤）"
            } else {
                state.danmakuBlockedKeywords.joinToString(" · ")
            },
            trailingText = if (state.danmakuBlockedKeywords.isEmpty()) "设置" else "${state.danmakuBlockedKeywords.size} 条",
            onClick = { showBlockedKeywordsDialog = true },
        )
        UvUSettingDivider()
        UvUAdaptiveSliderRow(
            title = "默认弹幕描边",
            valueLabel = if (state.danmakuStrokeWidth <= 0f) "无描边" else "%.1fpx".format(state.danmakuStrokeWidth),
            value = state.danmakuStrokeWidth,
            valueRange = 0f..6f,
            onValueChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuStrokeWidth = v) } } },
            isTv = isTv,
        )
        UvUSettingDivider()
        UvUAdaptiveSliderRow(
            title = "默认同屏弹幕上限",
            valueLabel = if (state.danmakuMaxOnScreen <= 0) "自动" else "${state.danmakuMaxOnScreen} 条",
            value = state.danmakuMaxOnScreen.toFloat().coerceIn(0f, 300f),
            valueRange = 0f..300f,
            onValueChange = { v -> scope.launch { settingsStore.update { it.copy(danmakuMaxOnScreen = v.toInt()) } } },
            isTv = isTv,
        )

        UvUAdvancedFoldout(
            title = "高级匹配与数据源",
            summary = "弹弹play 网关/凭证 · 匹配优先级 · Bangumi 源 · 代理 · 渲染引擎",
            expanded = advancedExpanded,
            onToggle = { advancedExpanded = !advancedExpanded },
        ) {
            UvUSwitchRow(
                title = "弹弹play 内置 UnU 网关代理",
                subtitle = "默认开启，无需 AppId/代理即可直连；关闭后改用下方自填凭证直连官方",
                checked = state.dandanplayUseProxy,
                onCheckedChange = { checked ->
                    scope.launch { settingsStore.update { it.copy(dandanplayUseProxy = checked) } }
                },
            )
            UvUSettingDivider()
            UvUActionRow(
                title = "弹弹play 自填账号与 API",
                subtitle = when {
                    state.dandanplayUseProxy -> "当前走内置 UnU 网关代理（关闭上方开关后生效）"
                    state.dandanplayAppId.isBlank() -> "留空则不发起弹弹play 弹幕请求"
                    else -> "AppId: ${state.dandanplayAppId}"
                },
                trailingText = when {
                    state.dandanplayUseProxy -> "代理优先"
                    state.dandanplayAppId.isBlank() -> "未配置"
                    else -> "已配置"
                },
                onClick = { showDandanDialog = true },
            )
            UvUSettingDivider()
            Text(
                text = "弹幕匹配优先级",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
            DanmakuMatchOrderList(
                current = parseDanmakuMatchOrder(state.danmakuMatchPriority),
                onChange = { next ->
                    scope.launch {
                        settingsStore.update { it.copy(danmakuMatchPriority = next.map { m -> m.name }) }
                    }
                },
                isTv = isTv,
            )
            UvUSettingDivider()
            UvUActionRow(
                title = "路径 TMDB 正则",
                subtitle = state.tmdbIdMatchPattern,
                trailingText = "编辑",
                onClick = { showTmdbDialog = true },
            )
            UvUSettingDivider()
            val bangumiLabel = when (state.bangumiDataSource.preset) {
                BangumiSourcePreset.GATEWAY -> "内置 UnU 网关"
                BangumiSourcePreset.OFFICIAL -> "官方直连"
                BangumiSourcePreset.CUSTOM -> "自定义镜像"
            }
            val bangumiSubtitle = when (state.bangumiDataSource.preset) {
                BangumiSourcePreset.GATEWAY -> "免代理直连（默认推荐）"
                BangumiSourcePreset.OFFICIAL -> OFFICIAL_BANGUMI_ENDPOINTS.apiBaseUrl
                BangumiSourcePreset.CUSTOM -> state.bangumiDataSource.customApiBaseUrl
            }
            UvUPickerRow(
                title = "Bangumi 评论数据源",
                subtitle = bangumiSubtitle,
                valueLabel = bangumiLabel,
                onClick = { showBangumiPicker = true },
            )
            if (state.bangumiDataSource.preset == BangumiSourcePreset.CUSTOM) {
                UvUSettingDivider()
                UvUActionRow(
                    title = "编辑自定义 Bangumi 镜像",
                    trailingText = "修改",
                    onClick = { showCustomBangumiDialog = true },
                )
            }
            UvUSettingDivider()
            UvUActionRow(
                title = "插件可选网络代理",
                subtitle = state.networkProxyUrl.ifBlank { "未配置（直连；仅作用于弹幕与 Bangumi，不影响本地 SMB/WebDAV）" },
                trailingText = if (state.networkProxyUrl.isBlank()) "直连" else "已启用",
                onClick = { showNetworkProxyDialog = true },
            )
            UvUSettingDivider()
            val engineOptions = remember {
                danmakuEnginePresentations.map { preset ->
                    val shortLabel = when (preset.type) {
                        DanmakuEngineType.ATLAS -> "Atlas 批渲染"
                        DanmakuEngineType.COMPOSE -> "Canvas 原生"
                    }
                    UvUSegmentedOption(preset.type.name, shortLabel)
                }
            }
            UvUSegmentedRow(
                title = "弹幕渲染引擎",
                subtitle = danmakuEngineBriefSummary,
                options = engineOptions,
                selectedValue = state.danmakuEngine,
                onSelect = { engineName ->
                    scope.launch { settingsStore.update { it.copy(danmakuEngine = engineName) } }
                },
                isTv = isTv,
            )
        }
    }

    if (isTv) {
        UvUSettingCard {
            bodyContent()
        }
    } else {
        UvUCollapsibleCard(
            title = "弹幕与评论",
            summary = summaryText,
            icon = Icons.Rounded.Subtitles,
            expanded = cardExpanded,
            onToggle = { cardExpanded = !cardExpanded },
            headerTrailing = {
                Switch(
                    checked = state.recognizeAnime,
                    onCheckedChange = { checked ->
                        scope.launch { settingsStore.update { it.copy(recognizeAnime = checked) } }
                    },
                )
            },
        ) {
            bodyContent()
        }
    }

    if (showDandanDialog) {
        DandanplayCredentialsDialog(
            initialAppId = state.dandanplayAppId,
            initialAppSecret = state.dandanplayAppSecret,
            initialBaseUrl = state.dandanplayBaseUrl,
            initialAllowInsecureTls = state.dandanplayAllowInsecureTls,
            onSave = { appId, appSecret, baseUrl, allowInsecureTls ->
                scope.launch {
                    settingsStore.update {
                        it.copy(
                            dandanplayAppId = appId,
                            dandanplayAppSecret = appSecret,
                            dandanplayBaseUrl = baseUrl,
                            dandanplayAllowInsecureTls = allowInsecureTls,
                        )
                    }
                    showMessage("已保存弹弹play 凭证与 API 配置")
                }
                showDandanDialog = false
            },
            onDismiss = { showDandanDialog = false },
        )
    }

    if (showTmdbDialog) {
        UvUTextEditDialog(
            title = "路径 TMDB 正则",
            initialValue = state.tmdbIdMatchPattern,
            label = "正则表达式",
            placeholder = DEFAULT_TMDB_REGEX,
            helperText = "用于从目录或文件名提取 TMDB 编号，第 1 或第 2 捕获组应为数字 ID。",
            defaultValue = DEFAULT_TMDB_REGEX,
            onSave = { pattern ->
                scope.launch {
                    settingsStore.update { it.copy(tmdbIdMatchPattern = pattern.ifBlank { DEFAULT_TMDB_REGEX }) }
                    showMessage("已更新 TMDB 路径正则")
                }
            },
            onDismiss = { showTmdbDialog = false },
        )
    }

    if (showBangumiPicker) {
        UvUOptionPickerSheetOrDialog(
            title = "Bangumi 评论数据源",
            options = listOf(
                UvUPickerOption(
                    value = BangumiSourcePreset.GATEWAY,
                    label = "内置 UnU 网关（推荐）",
                    subtitle = "免代理手机/TV 直连，含头像图片网关",
                ),
                UvUPickerOption(
                    value = BangumiSourcePreset.OFFICIAL,
                    label = "Bangumi 官方直连",
                    subtitle = "${OFFICIAL_BANGUMI_ENDPOINTS.apiBaseUrl}（支持完整真人剧与续集关系图，可配插件代理）",
                ),
                UvUPickerOption(
                    value = BangumiSourcePreset.CUSTOM,
                    label = "自定义 HTTPS 镜像",
                    subtitle = state.bangumiDataSource.customApiBaseUrl.ifBlank { "配置自建或第三方 HTTPS 镜像端点" },
                ),
            ),
            selectedValue = state.bangumiDataSource.preset,
            onSelect = { preset ->
                when (preset) {
                    BangumiSourcePreset.GATEWAY, BangumiSourcePreset.OFFICIAL -> {
                        scope.launch {
                            settingsStore.update {
                                it.copy(bangumiDataSource = it.bangumiDataSource.copy(preset = preset))
                            }
                        }
                    }
                    BangumiSourcePreset.CUSTOM -> {
                        showCustomBangumiDialog = true
                    }
                }
            },
            onDismiss = { showBangumiPicker = false },
            isTv = isTv,
        )
    }

    if (showNetworkProxyDialog) {
        PluginNetworkProxyDialog(
            initialProxyUrl = state.networkProxyUrl,
            onSave = { normalizedProxy ->
                showNetworkProxyDialog = false
                scope.launch {
                    settingsStore.update { it.copy(networkProxyUrl = normalizedProxy) }
                    showMessage(if (normalizedProxy.isEmpty()) "已清除插件代理，恢复直连" else "已启用插件代理：$normalizedProxy")
                }
            },
            onDismiss = { showNetworkProxyDialog = false },
        )
    }

    if (showCustomBangumiDialog) {
        CustomBangumiEndpointDialog(
            initial = state.bangumiDataSource,
            onConfirm = { updated ->
                showCustomBangumiDialog = false
                scope.launch {
                    settingsStore.update { it.copy(bangumiDataSource = updated) }
                    showMessage("已启用自定义 Bangumi 镜像")
                }
            },
            onDismiss = { showCustomBangumiDialog = false },
        )
    }

    if (showBlockedKeywordsDialog) {
        UvUTextEditDialog(
            title = "弹幕屏蔽关键词",
            initialValue = state.danmakuBlockedKeywords.joinToString(", "),
            label = "关键词（逗号分隔）",
            placeholder = "例如: 剧透, 前排, 打卡",
            helperText = "命中任意关键词（忽略大小写）的弹幕将自动隐藏；清空即关闭关键词屏蔽。",
            defaultValue = "",
            onSave = { raw ->
                val parsed = raw.split(',', '，', '\n', ';', '；')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .take(64)
                scope.launch {
                    settingsStore.update { it.copy(danmakuBlockedKeywords = parsed) }
                    showMessage(if (parsed.isEmpty()) "已清空弹幕屏蔽关键词" else "已保存 ${parsed.size} 个屏蔽关键词")
                }
            },
            onDismiss = { showBlockedKeywordsDialog = false },
        )
    }
}

@Composable
private fun PluginNetworkProxyDialog(
    initialProxyUrl: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var raw by remember(initialProxyUrl) { mutableStateOf(initialProxyUrl) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("插件可选网络代理") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "仅作用于弹幕与 Bangumi 请求，不会影响本地 SMB / WebDAV 媒体播放。支持 http://host:port 或 socks5://host:port（不支持 user:pass@）。留空即直连。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TvFriendlyOutlinedTextField(
                    value = raw,
                    onValueChange = {
                        raw = it
                        error = null
                    },
                    label = { Text("代理地址") },
                    placeholder = { Text("例如 http://127.0.0.1:7890") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { msg ->
                    Text(msg, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val normalized = normalizePluginNetworkProxyUrl(raw)
                    if (normalized == null) {
                        error = "格式无效：仅支持无凭据的 http://host:port 或 socks5://host:port"
                    } else {
                        onSave(normalized)
                    }
                },
                modifier = Modifier.tvFocusHighlight(),
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) {
                Text("取消")
            }
        },
    )
}

@Composable
private fun DandanplayCredentialsDialog(
    initialAppId: String,
    initialAppSecret: String,
    initialBaseUrl: String,
    initialAllowInsecureTls: Boolean,
    onSave: (appId: String, appSecret: String, baseUrl: String, allowInsecureTls: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var appId by remember(initialAppId) { mutableStateOf(initialAppId) }
    var appSecret by remember(initialAppSecret) { mutableStateOf(initialAppSecret) }
    var secretVisible by remember { mutableStateOf(false) }
    var baseUrl by remember(initialBaseUrl) { mutableStateOf(initialBaseUrl) }
    var allowInsecureTls by remember(initialAllowInsecureTls) { mutableStateOf(initialAllowInsecureTls) }
    var error by remember { mutableStateOf<String?>(null) }

    val isCustomHttpsEndpoint = remember(baseUrl) {
        val trimmed = baseUrl.trim()
        if (trimmed.isEmpty()) return@remember false
        val parsed = parseHttpsBaseUrl(trimmed)
        parsed.isValid && parsed.normalizedUrl != AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("弹弹play 账号与 API") },
        text = {
            val focusManager = LocalFocusManager.current
            val moveNext = {
                focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next)
            }
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TvFriendlyOutlinedTextField(
                    value = appId,
                    onValueChange = { appId = it },
                    label = { Text("AppId") },
                    placeholder = { Text("留空则不发起弹弹play 请求") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                TvFriendlyOutlinedTextField(
                    value = appSecret,
                    onValueChange = { appSecret = it },
                    label = { Text("AppSecret") },
                    placeholder = { Text("Android Keystore 加密存储") },
                    singleLine = true,
                    visualTransformation = if (secretVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(
                            onClick = { secretVisible = !secretVisible },
                            modifier = Modifier.tvFocusHighlight(),
                        ) {
                            Icon(
                                imageVector = if (secretVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                contentDescription = if (secretVisible) "隐藏密钥" else "显示密钥",
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                TvFriendlyOutlinedTextField(
                    value = baseUrl,
                    onValueChange = {
                        baseUrl = it
                        error = null
                    },
                    label = { Text("API 地址 (HTTPS)") },
                    placeholder = { Text(AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { moveNext() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (isCustomHttpsEndpoint) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusGroup()
                            .tvFocusHighlight()
                            .toggleable(
                                value = allowInsecureTls,
                                role = Role.Switch,
                                onValueChange = { allowInsecureTls = it },
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "允许自签 HTTPS 证书",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = allowInsecureTls, onCheckedChange = null)
                    }
                    Text(
                        "仅对该自定义 API 源生效，不影响官方接口与其他连接。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                error?.let { msg ->
                    Text(msg, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val trimmedUrl = baseUrl.trim()
                    val resolvedUrl = if (trimmedUrl.isEmpty()) {
                        AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL
                    } else {
                        val validation = parseHttpsBaseUrl(trimmedUrl)
                        if (!validation.isValid) {
                            error = "API 地址无效：${validation.errorMessage ?: "必须使用 https://"}"
                            return@TextButton
                        }
                        validation.normalizedUrl!!
                    }
                    val effectiveAllowInsecure =
                        allowInsecureTls && resolvedUrl != AnimePluginSettings.DEFAULT_DANDANPLAY_BASE_URL
                    onSave(appId.trim(), appSecret.trim(), resolvedUrl, effectiveAllowInsecure)
                },
                modifier = Modifier.tvFocusHighlight(),
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) { Text("取消") }
        },
    )
}

@Composable
private fun CustomBangumiEndpointDialog(
    initial: BangumiPluginSourceSettings,
    onConfirm: (BangumiPluginSourceSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    var site by remember { mutableStateOf(initial.customSiteBaseUrl) }
    var api by remember { mutableStateOf(initial.customApiBaseUrl) }
    var nextApi by remember { mutableStateOf(initial.customNextApiBaseUrl) }
    var image by remember { mutableStateOf(initial.customImageBaseUrl) }
    var allowInsecureTls by remember(initial) { mutableStateOf(initial.allowInsecureTls) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("自定义 Bangumi 镜像 (HTTPS)") },
        text = {
            val focusManager = LocalFocusManager.current
            val moveNext = {
                focusManager.moveFocus(FocusDirection.Down) || focusManager.moveFocus(FocusDirection.Next)
            }
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TvFriendlyOutlinedTextField(
                    value = site,
                    onValueChange = { site = it },
                    label = { Text("站点 URL") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                TvFriendlyOutlinedTextField(
                    value = api,
                    onValueChange = { api = it },
                    label = { Text("v0 API URL") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                TvFriendlyOutlinedTextField(
                    value = nextApi,
                    onValueChange = { nextApi = it },
                    label = { Text("Next API URL") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { moveNext() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                TvFriendlyOutlinedTextField(
                    value = image,
                    onValueChange = { image = it },
                    label = { Text("图片 URL") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { moveNext() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusGroup()
                        .tvFocusHighlight()
                        .toggleable(
                            value = allowInsecureTls,
                            role = Role.Switch,
                            onValueChange = { allowInsecureTls = it },
                        )
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "允许自签 HTTPS 证书",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = allowInsecureTls, onCheckedChange = null)
                }
                Text(
                    "注意：自定义镜像由您自行托管或指定，自签放行仅对上方镜像端点生效，不影响官方源与第三方公网链接。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onDismiss, modifier = Modifier.tvFocusHighlight()) { Text("取消") }
                Spacer(Modifier.width(8.dp))
                TextButton(
                    onClick = {
                        val validation = validateBangumiCustomEndpoints(site, api, nextApi, image)
                        if (validation != null) {
                            error = validation
                        } else {
                            val provisional = initial.copy(
                                preset = BangumiSourcePreset.CUSTOM,
                                customSiteBaseUrl = site.trim().trimEnd('/'),
                                customApiBaseUrl = api.trim().trimEnd('/'),
                                customNextApiBaseUrl = nextApi.trim().trimEnd('/'),
                                customImageBaseUrl = image.trim().trimEnd('/'),
                                allowInsecureTls = allowInsecureTls,
                            )
                            onConfirm(
                                provisional.copy(
                                    thirdPartyDisclaimerAcceptedFor = provisional.customIdentity(),
                                ),
                            )
                        }
                    },
                    modifier = Modifier.tvFocusHighlight(),
                ) {
                    Text("确认并启用")
                }
            }
        },
    )
}
