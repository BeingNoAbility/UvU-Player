package io.github.beingnoability.uvuplayer.core.text

/**
 * 播放器核心模块的纯算法 CJK 匹配词表与字符集常量（不含任何 UI 展示文案或异常消息）。
 */
internal object PlayerCjkLexicon {
    const val DEFAULT_AUDIO_TRACK_PATTERN: String =
        "ja-Jpan-JP|Japanese|日本語|日语|日文|\\bja\\b|\\bjpn\\b"

    const val DEFAULT_SUBTITLE_TRACK_PATTERN: String =
        "zh-Hans-cn|zh-Hans|Simplified Chinese|简体|简中|中文字幕|\\bchs\\b|\\bsc\\b|zh_CN|zho|chi"

    const val AUDIO_TRACK_PRESET_ZH_PATTERN: String =
        "zh-Hans|zh-Hant|Chinese|中文|国语|普通话|粤语|\\bzh\\b|\\bchi\\b|\\bzho\\b"

    const val AUDIO_TRACK_PRESET_EN_PATTERN: String =
        "English|英语|英文|\\ben\\b|\\beng\\b"

    val SIBLING_SUBTITLE_SC_CJK_TAGS: Set<String> = setOf(
        "简体", "简中", "简日", "简英", "简双", "简体中文",
    )

    val SIBLING_SUBTITLE_TC_CJK_TAGS: Set<String> = setOf(
        "繁体", "繁體", "繁中", "繁日", "繁英", "繁体中文", "繁體中文",
    )

    val CHARSET_HINT_KO_TOKENS: List<String> = listOf("韩", "韓")
    val CHARSET_HINT_RU_TOKENS: List<String> = listOf("俄")
    val CHARSET_HINT_JA_TOKENS: List<String> = listOf("日文", "日语", "日語")
    val CHARSET_HINT_TC_TOKENS: List<String> = listOf("繁")
    val CHARSET_HINT_SC_TOKENS: List<String> = listOf("简")

    /** 简体中文专属高频字（与繁体字形区分明显）。 */
    val COMMON_SC_ONLY_CHARS: Set<Char> = setOf(
        '这', '个', '们', '来', '为', '说', '会', '没', '么', '还', '对', '让', '给', '过', '时', '间',
        '发', '现', '经', '从', '进', '点', '听', '简', '体', '测', '试', '编', '码', '识', '转', '换',
        '验', '证', '国', '学', '电', '视', '开', '关', '无', '与', '后', '里', '机', '动', '画', '样',
        '声', '欢', '迎', '请', '谢', '问', '题', '应', '该', '实', '际', '结', '果', '选', '择', '设',
        '置', '显', '语', '频', '播', '放', '暂', '停', '继', '续', '观', '看', '级', '线', '网', '络',
    )

    /** 繁体中文专属高频字（与简体字形区分明显）。 */
    val COMMON_TC_ONLY_CHARS: Set<Char> = setOf(
        '這', '個', '們', '來', '為', '說', '會', '沒', '麼', '還', '對', '讓', '給', '過', '時', '間',
        '發', '現', '經', '從', '進', '點', '聽', '簡', '體', '測', '試', '編', '碼', '識', '轉', '換',
        '驗', '證', '國', '學', '電', '視', '開', '關', '無', '與', '後', '裡', '機', '動', '畫', '樣',
        '聲', '歡', '迎', '請', '謝', '問', '題', '應', '該', '實', '際', '結', '果', '選', '擇', '設',
        '置', '顯', '語', '頻', '繁', '暫', '停', '繼', '續', '觀', '級', '線', '網', '絡', '點', '別',
    )

    val SMB_CREDENTIAL_ERROR_TOKENS: List<String> = listOf(
        "smb 凭据",
        "smb credential",
    )

    val SMB_CONN_MISSING_ERROR_TOKENS: List<String> = listOf(
        "smb 连接不存在",
        "smb connection does not exist",
        "smb connection not found",
    )

    val SMB_CONN_FAILED_ERROR_TOKENS: List<String> = listOf(
        "smb 连接失败",
        "smb 播放会话",
        "smb connection failed",
        "smb playback session",
        "smb read",
        "smb client",
    )

    val WEBDAV_CREDENTIAL_ERROR_TOKENS: List<String> = listOf(
        "webdav 凭据",
        "webdav credential",
    )

    val WEBDAV_CONN_MISSING_ERROR_TOKENS: List<String> = listOf(
        "webdav 连接不存在",
        "webdav connection",
    )

    val SWITCH_ENGINE_NON_ELIGIBLE_ERROR_TOKENS: List<String> = listOf(
        "超时", "timeout", "timed out",
        "401", "403", "404", "410",
        "拒绝访问", "凭据", "密码", "认证", "unauthorized", "forbidden", "access denied",
        "denied access", "credential", "password", "authentication",
        "连接失败", "无法连接", "网络", "network", "unknownhost", "unreachable", "connection refused",
        "connection failed", "cannot connect",
        "tls", "ssl", "证书", "certificate", "handshake", "pkix", "trust anchor",
        "enoent", "文件不存在", "找不到文件", "no such file", "file not found", "does not exist",
        "来源插件未安装", "source plugin not installed",
    )

    val PLAYER_ERR_NETWORK_TOKENS: List<String> = listOf(
        "unreachable", "network", "timed out", "timeout", "网络", "超时",
    )

    val PLAYER_ERR_PERMISSION_TOKENS: List<String> = listOf(
        "permission", "401", "403", "unauthorized", "forbidden",
        "access denied", "denied access", "拒绝访问", "认证失败",
    )

    val PLAYER_ERR_MISSING_FILE_TOKENS: List<String> = listOf(
        "no such file", "enoent", "找不到文件",
    )

    val PLAYER_ERR_NOT_FOUND_TOKENS: List<String> = listOf(
        "404", "not found", "文件不存在",
    )

    val PLAYER_ERR_TLS_TOKENS: List<String> = listOf(
        "tls", "certificate", "ssl", "handshake", "证书",
    )

    val PLAYER_ERR_LOAD_FAILED_TOKENS: List<String> = listOf(
        "loading failed", "failed to open", "解封装失败", "打开失败",
    )

    val PLAYER_ERR_ENGINE_INIT_TOKENS: List<String> = listOf(
        "mpv create failed", "failed to create compatibility engine", "无法创建兼容内核",
    )

    fun isCjkIdeograph(ch: Char): Boolean = ch in '\u4E00'..'\u9FFF'

    fun containsCjkIdeograph(text: String): Boolean = text.any(::isCjkIdeograph)

    fun containsAnyToken(lowerText: String, tokens: List<String>): Boolean =
        tokens.any { it in lowerText }
}
