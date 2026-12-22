package io.github.beingnoability.uvuplayer.domain

/**
 * 顶级媒体库分类提示（驱动 Bangumi 服务端 `filter.type` 路由）。
 */
enum class MediaCategoryHint {
    ANIME,
    REAL,
    MOVIE,
    AUTO,
    ;

    fun primaryBangumiTypes(): List<Int> = when (this) {
        ANIME -> listOf(2)
        REAL -> listOf(6)
        MOVIE -> listOf(2, 6)
        AUTO -> listOf(2)
    }
}

/** 作品形态提示（防止 TV/剧场版/OVA 跨形态误绑，也用于目录共识缓存读取防误用）。 */
enum class MediaFormHint {
    TV,
    MOVIE,
    OVA,
    SP,
    UNKNOWN,
}

/**
 * 从脱敏逻辑路径、文件名与同目录视频列表一次性解析出的结构化媒体身份信号，
 * 行为受 `spec/fixtures/media_identity_signals.json` 黄金回归夹具守卫。
 */
data class MediaIdentitySignals(
    val fileName: String,
    val logicalPath: String,
    val categoryHint: MediaCategoryHint,
    val mediaFormHint: MediaFormHint,
    val seriesRoot: String,
    val arcSubtitle: String?,
    val seasonHint: Int?,
    val isFinalSeason: Boolean,
    val episodeHint: Int?,
    val yearHint: Int?,
    val queryCandidates: List<String>,
    val regularSiblingCount: Int,
    val siblingMinEpisode: Int?,
    val siblingMaxEpisode: Int?,
    val isHeterogeneousFolder: Boolean,
    val normalizedParentDir: String,
    val isGenericFolder: Boolean,
    val partHint: Int? = null,
    val isSpecial: Boolean = false,
    val specialIndex: Int? = null,
    val episodeDecimalHint: Double? = null,
)

object MediaIdentityParser {
    private val mediaExtensions = setOf(
        "mkv", "mp4", "avi", "ts", "m2ts", "mts", "webm", "flv",
        "mov", "wmv", "rmvb", "rm", "m4v", "mpg", "mpeg", "vob", "ogm", "3gp",
    )

    /** 繁简与日文新字体轻量化共享折叠表（Kotlin/Go 逐字一致，仅用于比对/评分，不破坏原始搜索词）。 */
    private val cjkFoldTable: Map<Char, Char> = mapOf(
        '龍' to '龙', '竜' to '龙', '劍' to '剑', '剣' to '剑', '戰' to '战', '戦' to '战', '記' to '记', '紀' to '纪',
        '國' to '国', '學' to '学', '園' to '园', '愛' to '爱', '戀' to '恋', '夢' to '梦', '桜' to '樱', '櫻' to '樱',
        '蒼' to '苍', '紅' to '红', '黒' to '黑', '繪' to '绘', '絵' to '绘', '聲' to '声', '響' to '响', '進' to '进',
        '撃' to '击', '擊' to '击', '無' to '无', '雙' to '双', '騎' to '骑', '師' to '师', '術' to '术', '廻' to '回',
        '呪' to '咒', '滅' to '灭', '遊' to '游', '鍛' to '锻', '劇' to '剧', '場' to '场', '電' to '电', '動' to '动',
        '畫' to '画', '話' to '话', '終' to '终', '結' to '结', '編' to '编', '襲' to '袭', '覺' to '觉', '聖' to '圣',
        '靈' to '灵', '霊' to '灵', '銀' to '银', '鉄' to '铁', '鐵' to '铁', '鋼' to '钢', '錬' to '炼', '煉' to '炼',
        '鎖' to '锁', '鏈' to '链', '鋸' to '锯', '悪' to '恶', '惡' to '恶', '獣' to '兽', '獸' to '兽', '機' to '机',
        '達' to '达', '艦' to '舰', '隊' to '队', '島' to '岛', '風' to '风', '雲' to '云', '霧' to '雾', '華' to '华',
        '葉' to '叶', '薬' to '药', '藥' to '药', '獨' to '独', '語' to '语', '錄' to '录', '録' to '录', '傳' to '传',
        '伝' to '传', '説' to '说', '說' to '说', '異' to '异', '轉' to '转', '転' to '转', '開' to '开', '關' to '关',
        '門' to '门', '間' to '间', '時' to '时', '鐘' to '钟', '鈴' to '铃', '鳴' to '鸣', '鳥' to '鸟', '鶴' to '鹤',
        '貓' to '猫', '獅' to '狮', '馬' to '马', '魚' to '鱼', '澤' to '泽', '沢' to '泽', '邊' to '边', '辺' to '边',
        '廣' to '广', '広' to '广', '應' to '应', '応' to '应', '總' to '总', '総' to '总', '續' to '续', '続' to '续',
        '絕' to '绝', '絶' to '绝', '對' to '对', '対' to '对', '與' to '与', '為' to '为', '從' to '从', '來' to '来',
        '這' to '这', '個' to '个', '們' to '们', '會' to '会', '見' to '见', '親' to '亲', '觀' to '观', '實' to '实',
        '実' to '实', '體' to '体', '変' to '变', '變' to '变', '樂' to '乐', '楽' to '乐', '館' to '馆', '書' to '书',
        '買' to '买', '賣' to '卖', '車' to '车', '東' to '东', '長' to '长', '閃' to '闪', '問' to '问', '聞' to '闻',
        '陽' to '阳', '陰' to '阴', '階' to '阶', '際' to '际', '陸' to '陆', '陳' to '陈', '險' to '险', '隨' to '随',
        '隱' to '隐', '難' to '难', '離' to '离', '雜' to '杂', '雞' to '鸡', '靜' to '静', '頭' to '头', '題' to '题',
        '顔' to '颜', '顏' to '颜', '願' to '愿', '類' to '类', '飛' to '飞', '飯' to '饭', '飲' to '饮', '飾' to '饰',
        '餘' to '余', '験' to '验', '驗' to '验', '驅' to '驱', '驚' to '惊', '髮' to '发', '發' to '发', '鬥' to '斗',
        '鮮' to '鲜', '鯨' to '鲸', '鳳' to '凤', '鴉' to '鸦', '麗' to '丽', '點' to '点', '黨' to '党', '齊' to '齐',
        '斉' to '齐', '齒' to '齿', '歯' to '齿', '龜' to '龟', '亀' to '龟', '菓' to '果', '萬' to '万', '專' to '专',
        '業' to '业', '叢' to '丛', '絲' to '丝', '兩' to '两', '嚴' to '严', '喪' to '丧', '豐' to '丰', '臨' to '临',
        '舉' to '举', '義' to '义', '烏' to '乌', '喬' to '乔', '習' to '习', '鄉' to '乡', '亂' to '乱', '爭' to '争',
        '亞' to '亚', '產' to '产', '畝' to '亩', '億' to '亿', '僅' to '仅', '倉' to '仓', '儀' to '仪', '優' to '优',
        '價' to '价', '兒' to '儿', '蘭' to '兰', '興' to '兴', '茲' to '兹', '養' to '养', '內' to '内', '岡' to '冈',
        '冊' to '册', '寫' to '写', '軍' to '军', '農' to '农', '沖' to '冲', '決' to '决', '況' to '况', '凍' to '冻',
        '淨' to '净', '涼' to '凉', '減' to '减', '幾' to '几', '憑' to '凭', '凱' to '凯', '鑿' to '凿', '劃' to '划',
        '劉' to '刘', '則' to '则', '剛' to '刚', '創' to '创', '刪' to '删', '別' to '别', '剄' to '刭', '劑' to '剂',
        '勸' to '劝', '辦' to '办', '務' to '务', '勵' to '励', '勁' to '劲', '勞' to '劳', '勢' to '势', '勳' to '勋',
        '區' to '区', '醫' to '医', '協' to '协', '單' to '单', '盧' to '卢', '衛' to '卫', '卻' to '却', '廠' to '厂',
        '廳' to '厅', '歷' to '历', '曆' to '历', '壓' to '压', '厭' to '厌', '厲' to '厉', '參' to '参', '號' to '号',
        '嘆' to '叹', '聽' to '听', '啓' to '启', '啟' to '启', '吳' to '吴', '員' to '员', '喚' to '唤', '塊' to '块',
        '堅' to '坚', '壇' to '坛', '壞' to '坏', '壘' to '垒', '墳' to '坟', '墮' to '堕', '夠' to '够', '奪' to '夺',
        '獎' to '奖', '奧' to '奥', '妝' to '妆', '婦' to '妇', '媽' to '妈', '嬌' to '娇', '寧' to '宁', '寶' to '宝',
        '審' to '审', '寬' to '宽', '寵' to '宠', '將' to '将', '尋' to '寻', '導' to '导', '層' to '层', '屆' to '届',
        '屬' to '属', '歲' to '岁', '嶺' to '岭', '嶽' to '岳', '嶼' to '屿', '幣' to '币', '帥' to '帅', '帳' to '帐',
        '帶' to '带', '幫' to '帮', '幹' to '干', '莊' to '庄', '慶' to '庆', '庫' to '库', '廟' to '庙', '廢' to '废',
        '棄' to '弃', '張' to '张', '強' to '强', '彈' to '弹', '歸' to '归', '當' to '当', '恆' to '恒', '恥' to '耻',
        '悅' to '悦', '懸' to '悬', '憫' to '悯', '惱' to '恼', '態' to '态', '慘' to '惨', '慣' to '惯', '憂' to '忧',
        '憲' to '宪', '憶' to '忆', '懷' to '怀', '戲' to '戏', '戶' to '户', '擴' to '扩', '掃' to '扫', '揚' to '扬',
        '換' to '换', '損' to '损', '搖' to '摇', '搶' to '抢', '護' to '护', '報' to '报', '擬' to '拟', '攏' to '拢',
        '擇' to '择', '擋' to '挡', '擔' to '担', '據' to '据', '擠' to '挤', '擺' to '摆', '擾' to '扰', '攝' to '摄',
        '敵' to '敌', '數' to '数', '齋' to '斋', '斷' to '断', '舊' to '旧', '曉' to '晓', '暫' to '暂', '殺' to '杀',
        '權' to '权', '條' to '条', '楊' to '杨', '極' to '极', '構' to '构', '槍' to '枪', '楓' to '枫', '樓' to '楼',
        '標' to '标', '樞' to '枢', '樣' to '样', '樹' to '树', '橋' to '桥', '橫' to '横', '檔' to '档', '檢' to '检',
        '歡' to '欢', '殘' to '残', '毀' to '毁', '畢' to '毕', '氣' to '气', '漢' to '汉', '沒' to '没', '潔' to '洁',
        '淺' to '浅', '淵' to '渊', '溫' to '温', '測' to '测', '湯' to '汤', '準' to '准', '溝' to '沟', '漁' to '渔',
        '滿' to '满', '漸' to '渐', '漿' to '浆', '潑' to '泼', '潤' to '润', '漲' to '涨', '濟' to '济', '濤' to '涛',
        '濫' to '滥', '濱' to '滨', '灘' to '滩', '灣' to '湾', '災' to '灾', '煙' to '烟', '煩' to '烦', '熱' to '热',
        '燒' to '烧', '燈' to '灯', '營' to '营', '燦' to '灿', '燭' to '烛', '爺' to '爷', '爾' to '尔', '牆' to '墙',
        '牘' to '牍', '犧' to '牺', '狀' to '状', '狹' to '狭', '獄' to '狱', '獻' to '献', '現' to '现', '瑪' to '玛',
        '環' to '环', '璽' to '玺', '瓊' to '琼', '疊' to '叠', '療' to '疗', '瘋' to '疯', '監' to '监', '盤' to '盘',
        '眾' to '众', '睜' to '睁', '瞞' to '瞒', '矚' to '瞩', '矯' to '矫', '礦' to '矿', '碼' to '码', '磚' to '砖',
        '確' to '确', '礙' to '碍', '禮' to '礼', '禱' to '祷', '禍' to '祸', '禦' to '御', '禪' to '禅', '種' to '种',
        '稱' to '称', '積' to '积', '穩' to '稳', '窮' to '穷', '窺' to '窥', '竅' to '窍', '競' to '竞', '筆' to '笔',
        '築' to '筑', '節' to '节', '範' to '范', '籠' to '笼', '籤' to '签', '簡' to '简', '糧' to '粮', '約' to '约',
        '級' to '级', '納' to '纳', '紛' to '纷', '紙' to '纸', '紐' to '纽', '線' to '线', '練' to '练', '組' to '组',
        '細' to '细', '織' to '织', '絆' to '绊', '經' to '经', '絞' to '绞', '絡' to '络', '給' to '给', '統' to '统',
        '繼' to '继', '維' to '维', '網' to '网', '羅' to '罗', '罰' to '罚', '罷' to '罢', '聯' to '联', '職' to '职',
        '肅' to '肃', '勝' to '胜', '腦' to '脑', '脫' to '脱', '臉' to '脸', '騰' to '腾', '臺' to '台', '藝' to '艺',
        '榮' to '荣', '藍' to '蓝', '蘇' to '苏', '處' to '处', '虛' to '虚', '蟲' to '虫', '蝕' to '蚀', '衝' to '冲',
        '裝' to '装', '製' to '制', '複' to '复', '規' to '规', '視' to '视', '覽' to '览', '觸' to '触', '訂' to '订',
        '計' to '计', '訊' to '讯', '討' to '讨', '訓' to '训', '設' to '设', '許' to '许', '訴' to '诉', '診' to '诊',
        '証' to '证', '證' to '证', '評' to '评', '詞' to '词', '試' to '试', '詩' to '诗', '該' to '该', '詳' to '详',
        '誤' to '误', '誰' to '谁', '課' to '课', '調' to '调', '談' to '谈', '請' to '请', '論' to '论', '諸' to '诸',
        '謀' to '谋', '謎' to '谜', '謝' to '谢', '謹' to '谨', '譜' to '谱', '譯' to '译', '議' to '议', '讀' to '读',
        '讓' to '让', '讚' to '赞', '貝' to '贝', '貞' to '贞', '負' to '负', '財' to '财', '貢' to '贡', '貧' to '贫',
        '貨' to '货', '販' to '贩', '貪' to '贪', '貫' to '贯', '責' to '责', '貴' to '贵', '貸' to '贷', '費' to '费',
        '貼' to '贴', '賀' to '贺', '資' to '资', '賊' to '贼', '賓' to '宾', '賜' to '赐', '賞' to '赏', '賢' to '贤',
        '質' to '质', '賴' to '赖', '賺' to '赚', '賽' to '赛', '贊' to '赞', '贈' to '赠', '贏' to '赢', '贖' to '赎',
        '趙' to '赵', '趕' to '赶', '跡' to '迹', '躍' to '跃', '軌' to '轨', '軒' to '轩', '軟' to '软', '較' to '较',
        '載' to '载', '輔' to '辅', '輕' to '轻', '輝' to '辉', '輩' to '辈', '輪' to '轮', '輯' to '辑', '輸' to '输',
        '轟' to '轰', '辭' to '辞', '遠' to '远', '違' to '违', '連' to '连', '運' to '运', '過' to '过', '適' to '适',
        '選' to '选', '遺' to '遗', '遙' to '遥', '遷' to '迁', '還' to '还', '邁' to '迈', '邏' to '逻', '郵' to '邮',
        '鄰' to '邻', '鄭' to '郑', '釋' to '释', '針' to '针', '釣' to '钓', '銃' to '铳', '銅' to '铜', '銘' to '铭',
        '銳' to '锐', '錯' to '错', '錢' to '钱', '錦' to '锦', '錫' to '锡', '鍵' to '键', '鍾' to '钟', '鎮' to '镇',
        '鏡' to '镜', '鑄' to '铸', '鑑' to '鉴', '鑒' to '鉴', '閉' to '闭', '閒' to '闲', '悶' to '闷', '閏' to '闰',
        '閣' to '阁', '閱' to '阅', '閻' to '阎', '闡' to '阐', '隸' to '隶', '隻' to '只', '頁' to '页', '頂' to '顶',
        '項' to '项', '順' to '顺', '須' to '须', '預' to '预', '頑' to '顽', '頓' to '顿', '領' to '领', '頰' to '颊',
        '頸' to '颈', '頻' to '频', '顆' to '颗', '額' to '额', '顧' to '顾', '顯' to '显', '飄' to '飘', '飽' to '饱',
        '駐' to '驻', '駒' to '驹', '駕' to '驾', '駛' to '驶', '駝' to '驼', '駭' to '骇', '騙' to '骗', '騷' to '骚',
        '驟' to '骤', '鬧' to '闹', '鬱' to '郁', '魯' to '鲁', '鯉' to '鲤', '鴻' to '鸿', '鵝' to '鹅', '鷹' to '鹰',
        '麥' to '麦', '麵' to '面', '黃' to '黄',
    )

    fun foldCjkVariants(input: String): String {
        if (input.isEmpty()) return input
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val mapped = when {
                ch in '\uFF01'..'\uFF5E' -> (ch.code - 0xFEE0).toChar()
                ch == '\u3000' -> ' '
                else -> cjkFoldTable[ch] ?: ch
            }
            sb.append(mapped)
        }
        return sb.toString()
    }

    fun normalizeForMatch(input: String): String {
        val folded = foldCjkVariants(input).lowercase()
        val sb = StringBuilder(folded.length)
        for (ch in folded) {
            if (ch.isLetterOrDigit() || ch in '\u4E00'..'\u9FFF' || ch in '\u3040'..'\u30FF' || ch in '\uAC00'..'\uD7AF') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private val animeCategoryFolders = setOf(
        "动画", "动漫", "番剧", "新番", "国漫", "日漫", "里番", "anime", "animation", "bangumi", "cartoon", "donghua",
    )
    private val realCategoryFolders = setOf(
        "电视剧", "剧集", "日剧", "美剧", "韩剧", "国产剧", "英剧", "港剧", "台剧", "纪录片", "综艺", "真人",
        "tv shows", "tv", "series", "drama", "dorama", "documentary",
    )
    private val movieCategoryFolders = setOf(
        "电影", "影片", "剧场版合集", "movie", "movies", "film", "films",
    )
    private val infraSegments = setOf(
        "openlist", "alist", "dav", "webdav", "media", "video", "videos", "downloads", "download",
        "dcim", "shared", "share", "nas", "mnt", "storage", "emulated", "0", "local", "root", "tmp", "temp",
    )
    private val genericFolderNames: Set<String> = buildSet {
        addAll(animeCategoryFolders)
        addAll(realCategoryFolders)
        addAll(movieCategoryFolders)
        addAll(infraSegments)
        addAll(setOf("视频", "下载", "合集", "剧场版", "新剧场版", "ova", "oad", "sp", "specials", "special", "特典", "tv", "tv版", "正片"))
    }

    private val techSingleTokens = setOf(
        "4k", "8k", "2160p", "1440p", "1080p", "720p", "576p", "480p", "uhd", "fhd", "hd",
        "hdr", "hdr10", "hdr10+", "dv", "dovi", "dolby", "vision", "sdr", "hlg", "pq",
        "hi10p", "hi10", "10bit", "8bit", "ma10p", "ma444", "444", "yuv420p10",
        "bdrip", "webrip", "web-dl", "webdl", "remux", "bluray", "blu-ray", "bdmv", "dvdrip", "hdtv", "tvrip",
        "x264", "x265", "h264", "h265", "h.264", "h.265", "hevc", "avc", "av1", "vp9", "mpeg2", "vc1",
        "flac", "aac", "ac3", "eac3", "ddp", "dd+", "ddp5.1", "dts", "dts-hd", "dtshd", "truehd", "atmos", "opus", "mp3", "lpcm", "pcm", "2.0", "5.1", "7.1", "2audio", "dual",
        "chs", "cht", "gb", "big5", "sc", "tc", "jp", "jpn", "chi", "zho", "eng", "jpsc", "jptc", "chs&jap", "cht&jap",
        "sub", "subs", "raw", "raws", "ass", "ssa", "srt", "pgs", "sup", "vobsub",
        "简日", "繁日", "简中", "繁中", "简体", "繁体", "双语", "简繁", "内嵌", "内封", "外挂", "字幕", "无字", "生肉", "熟肉", "压制", "重制", "修复", "高码", "高帧", "60fps", "120fps",
        "baha", "cr", "nf", "netflix", "amzn", "amazon", "b-global", "bilibili", "bili", "iqiyi", "youku", "disney+", "dsnp", "atvp",
        "dbd-raws", "dbd", "vcb-studio", "vcb-s", "vcb", "ani", "lolihouse", "nekomoe", "airota", "beansub",
        "fzsd", "mawen1250", "ank-raws", "reinforce", "snow-raws", "subpig", "kisssub", "sweetsub", "sakurato",
        "ktxp", "dmhy", "lilith-raws", "nc-raws", "subsplease", "erai-raws", "ember", "judas", "yameii",
        "vodes", "kamigami", "sumisora", "t.h.x", "u2-rip", "moozzi2", "beatrice-raws", "ohys-raws",
        "zero-raws", "leopard-raws", "philosophy-raws", "sgs", "mce", "opfans", "dmg", "hysub", "mingy",
        "桜都字幕组", "樱都字幕组", "漫猫字幕组", "澄空学园", "诸神字幕组", "幻樱字幕组", "极影字幕社",
        "千夏字幕组", "悠哈璃羽字幕社", "喵萌奶茶屋", "北宇治字幕组", "星空字幕组", "风车字幕组",
        "轻之国度", "雪飘工作室", "天香字幕社", "动漫国字幕组", "霜庭云花sub", "织梦字幕组",
    )

    private val bracketRegex = Regex("""\[([^\[\]]+)\]""")
    private val fullBracketRegex = Regex("""【([^【】]+)】""")
    private val crcRegex = Regex("""^[0-9A-Fa-f]{8}$""")
    private val yearExactRegex = Regex("""^(19[6-9]\d|20[0-3]\d)$""")
    private val yearAnywhereRegex = Regex("""(?:^|[\s(\[【.\-_])(19[6-9]\d|20[0-3]\d)(?:$|[\s)\]】.\-_])""")
    private val epBracketRegex = Regex("""^(?:EP?|第)?0*(\d{1,3})(?:\s*[-~]\s*\d{1,3})?(?:v\d+)?(?:集|话|話)?$""", RegexOption.IGNORE_CASE)
    private val techSplitRegex = Regex("""[\s_\-&+/,]+""")
    private val seasonSubfolderRegex = Regex(
        """(?i)(?:第\s*([一二三四五六七八九十\d]{1,2})\s*[季部期]|Season\s*(\d{1,2})|\bS0?(\d{1,2})\b|最终季|最終季|Final(?:\s+Season)?|完结篇|完結篇)""",
    )
    private val partSegmentRegex = Regex(
        """(?i)(?:\b(?:Part|Cour)\s*[-_. ]*([1-4]|IV|III|II|I)\b|第\s*([一二三四1-4])\s*(?:部分|クール)|(上|下)半季|(前|后|後)(?:篇|编|編)|(?:^|[\s._\-(\[【])(前|后|後)半(?:$|[\s._\-)\]】季篇]))""",
    )
    private val movieKeywordRegex = Regex("""(?i)(?:剧场版|劇場版|新剧场版|新劇場版|电影版|電影版|\bthe\s+movie\b|\bmovie\b)""")
    private val ovaKeywordRegex = Regex("""(?i)(?:\bova\b|\boad\b)""")
    private val spKeywordRegex = Regex("""(?i)(?:\bsp\d*\b|\bspecials?\b|特典|番外|特别篇|特別篇)""")
    private val extraFileRegex = Regex("""(?i)(?:^|[\s.\-_\[【(（])(?:ncop\d*|nced\d*|op\d*|ed\d*|pv\d*|cm\d*|menu\d*|menus|trailer|teaser|preview|creditless|interview|iv\d*|特典|预告|預告|花絮|映像特典|sp\d*|ova\d*|oad\d*|s00e\d+)(?:$|[\s.\-_\]】)）])""")
    private val releaseGroupHintRegex = Regex("""(?i)(?:字幕|压制|壓制|搬运|搬運|合集|工作室|学园|學園|sub|subs|raw|raws|team|studio|rip|fansub|house)$""")
    private val versionTokenRegex = Regex("""\s*\d+\.\d+(?:\+\d+\.\d+)?""")
    private val gluedAcronymPrefixRegex = Regex("""^([A-Za-z]{2,6})(?=[\u4E00-\u9FFF])""")
    private val cutTechTailRegex = Regex("""(?i)(?:[\s.\-_]+(?:2160p|1440p|1080p|720p|480p|4k|8k|hdr10\+?|hdr|dv|dovi|bdrip|webrip|web-?dl|remux|bluray|blu-?ray|x264|x265|hevc|avc|av1|10bit|hi10p|flac|aac|ddp|truehd|atmos).*$)""")
    private val cutEpisodeTailRegex = Regex("""(?i)(?:(?:^|[\s.\-_]+)(?:S\d{1,2}\s*E\d{1,3}(?:\.5)?|S\d{1,2}\s+\d{1,3}|\bEP?\s*\d{1,3}(?:\.5)?\b|第\s*\d{1,3}(?:\.5)?\s*[话話集]|(?:SP|OVA|OAD)\s*\d{1,3}\b).*$)""")
    private val trailingBareEpRegex = Regex("""(?:\s+[-_]\s*\d{1,3}(?:\.5)?(?:v\d+)?|\s+\d{2,3}(?:\.5)?(?:v\d+)?)$""")
    private val multiSpaceRegex = Regex("""\s+""")

    private enum class BracketKind {
        RELEASE_TAG, MEDIA_FORM, SEASON, EPISODE, YEAR, CRC, TITLE_CANDIDATE
    }

    /** 安全去除目录序数前缀（`4.第三季 游郭篇 -> 第三季 游郭篇`），绝不误伤 `2.5次元的诱惑` 或 `1.11`。 */
    fun stripSafeOrdinalPrefix(segment: String): String {
        val trimmed = segment.trim()
        val dotIdx = trimmed.indexOf('.')
        if (dotIdx !in 1..2) return trimmed
        val prefix = trimmed.substring(0, dotIdx)
        if (!prefix.all { it in '0'..'9' }) return trimmed
        if (dotIdx + 1 >= trimmed.length) return trimmed
        // 小数点后紧跟数字（如 2.5次元的诱惑 / 1.11）严禁剥离！
        if (trimmed[dotIdx + 1] in '0'..'9') return trimmed
        return trimmed.substring(dotIdx + 1).trim()
    }

    private fun stripKnownExtension(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex) return name
        val ext = name.substring(dot + 1).lowercase()
        return if (ext in mediaExtensions) name.substring(0, dot) else name
    }

    private fun parseCjkOrDigitInt(token: String): Int? = token.toIntOrNull() ?: when (token.trim()) {
        "一" -> 1
        "二" -> 2
        "三" -> 3
        "四" -> 4
        "五" -> 5
        "六" -> 6
        "七" -> 7
        "八" -> 8
        "九" -> 9
        "十" -> 10
        else -> null
    }

    private fun extractSeasonFromSegment(text: String): Pair<Int?, Boolean> {
        val folded = foldCjkVariants(text)
        val isFinal = folded.contains("最终季") || folded.contains("完结篇") ||
            Regex("(?i)\\bfinal(?:\\s+season)?\\b").containsMatchIn(folded)
        val m = seasonSubfolderRegex.find(folded)
        val num = m?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }?.let(::parseCjkOrDigitInt)
        return num to isFinal
    }

    fun extractPartHint(text: String): Int? {
        val folded = foldCjkVariants(text)
        val m = partSegmentRegex.find(folded) ?: return null
        val g1 = m.groupValues.getOrNull(1)?.trim().orEmpty()
        if (g1.isNotEmpty()) {
            return when (g1.uppercase()) {
                "1", "I" -> 1
                "2", "II" -> 2
                "3", "III" -> 3
                "4", "IV" -> 4
                else -> g1.toIntOrNull()
            }
        }
        val g2 = m.groupValues.getOrNull(2)?.trim().orEmpty()
        if (g2.isNotEmpty()) return parseCjkOrDigitInt(g2)
        val g3 = m.groupValues.getOrNull(3)?.trim().orEmpty()
        if (g3 == "上") return 1
        if (g3 == "下") return 2
        val g4 = m.groupValues.getOrNull(4)?.trim().orEmpty()
        if (g4 == "前") return 1
        if (g4 == "后" || g4 == "後") return 2
        val g5 = m.groupValues.getOrNull(5)?.trim().orEmpty()
        if (g5 == "前") return 1
        if (g5 == "后" || g5 == "後") return 2
        return null
    }

    private fun extractYear(text: String): Int? =
        yearAnywhereRegex.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun detectFormFromText(text: String, allowMixedTvMovie: Boolean): MediaFormHint {
        val folded = foldCjkVariants(text)
        val hasMovie = movieKeywordRegex.containsMatchIn(folded)
        val hasTv = Regex("(?i)(?:^|[^A-Za-z])tv(?:版|$|[^A-Za-z])").containsMatchIn(folded)
        if (hasMovie && hasTv && !allowMixedTvMovie) {
            return MediaFormHint.UNKNOWN
        }
        return when {
            hasMovie -> MediaFormHint.MOVIE
            ovaKeywordRegex.containsMatchIn(folded) -> MediaFormHint.OVA
            spKeywordRegex.containsMatchIn(folded) -> MediaFormHint.SP
            hasTv -> MediaFormHint.TV
            else -> MediaFormHint.UNKNOWN
        }
    }

    private fun classifyBracket(inner: String, isFirst: Boolean, hasOutsideText: Boolean): BracketKind {
        val t = inner.trim()
        if (t.isEmpty()) return BracketKind.RELEASE_TAG
        if (crcRegex.matches(t)) return BracketKind.CRC
        if (yearExactRegex.matches(t)) return BracketKind.YEAR
        epBracketRegex.matchEntire(t)?.let { m ->
            val n = m.groupValues[1].toIntOrNull()
            if (n != null && n > 0 && n !in setOf(480, 720, 1080, 2160)) return BracketKind.EPISODE
        }
        val foldedLower = foldCjkVariants(t).lowercase()
        if (foldedLower in techSingleTokens) return BracketKind.RELEASE_TAG
        val parts = foldedLower.split(techSplitRegex).filter { it.isNotEmpty() }
        if (parts.isNotEmpty() && parts.all { it in techSingleTokens || crcRegex.matches(it) || yearExactRegex.matches(it) }) {
            return BracketKind.RELEASE_TAG
        }
        if (releaseGroupHintRegex.containsMatchIn(foldedLower) && t.length <= 24) {
            return BracketKind.RELEASE_TAG
        }
        val (sNum, isFin) = extractSeasonFromSegment(t)
        val partNum = extractPartHint(t)
        if ((sNum != null || isFin || partNum != null) && t.length <= 18) {
            val remainder = partSegmentRegex.replace(seasonSubfolderRegex.replace(foldCjkVariants(t), ""), "").trim()
            if (remainder.isEmpty()) return BracketKind.SEASON
        }
        if (t.length <= 16 && detectFormFromText(t, allowMixedTvMovie = true) != MediaFormHint.UNKNOWN) {
            val remainder = movieKeywordRegex.replace(
                ovaKeywordRegex.replace(spKeywordRegex.replace(foldCjkVariants(t), ""), ""),
                "",
            ).trim()
            if (remainder.isEmpty()) return BracketKind.MEDIA_FORM
        }
        if (isFirst && hasOutsideText && t.length <= 28 && !t.any { it in '\u4E00'..'\u9FFF' && t.length > 8 }) {
            return BracketKind.RELEASE_TAG
        }
        return BracketKind.TITLE_CANDIDATE
    }

    private fun hasMeaningfulTitleChars(text: String): Boolean {
        var asciiLetters = 0
        for (ch in text) {
            if (ch in '\u4E00'..'\u9FFF' || ch in '\u3040'..'\u30FF' || ch in '\uAC00'..'\uD7AF') return true
            if (ch in 'A'..'Z' || ch in 'a'..'z') {
                asciiLetters++
                if (asciiLetters >= 2) return true
            }
        }
        return false
    }

    private data class ParsedFileName(
        val title: String,
        val extraTitles: List<String> = emptyList(),
        val seasonHint: Int?,
        val partHint: Int? = null,
        val isFinalSeason: Boolean,
        val mediaFormHint: MediaFormHint,
        val yearHint: Int?,
    )

    private fun parseFileNameCore(rawFileName: String): ParsedFileName {
        val stem = stripKnownExtension(rawFileName).trim()
        if (stem.isEmpty()) return ParsedFileName("", emptyList(), null, null, false, MediaFormHint.UNKNOWN, null)

        var seasonHint: Int? = EpisodeNumberExtractor.extractSeason(rawFileName)
        var partHint: Int? = extractPartHint(stem)
        var isFinal = false
        var formHint = MediaFormHint.UNKNOWN
        var yearHint = extractYear(stem)

        // 先检测【...】是否应保留（如【我推的孩子】官名保护）
        val withoutSquare = bracketRegex.replace(stem, " ")
        val withoutBoth = fullBracketRegex.replace(withoutSquare, " ")
        val outsideHasMeaningful = hasMeaningfulTitleChars(
            cutEpisodeTailRegex.replace(cutTechTailRegex.replace(withoutBoth, ""), ""),
        )

        var working = stem
        val fullMatches = fullBracketRegex.findAll(stem).toList()
        if (fullMatches.isNotEmpty()) {
            val sb = StringBuilder()
            var last = 0
            for (m in fullMatches) {
                sb.append(stem, last, m.range.first)
                val inner = m.groupValues[1].trim()
                val looksLikeGroupOrTag = releaseGroupHintRegex.containsMatchIn(foldCjkVariants(inner)) ||
                    classifyBracket(inner, isFirst = m.range.first == 0, hasOutsideText = false) == BracketKind.RELEASE_TAG
                if (outsideHasMeaningful && looksLikeGroupOrTag) {
                    sb.append(' ')
                } else {
                    // 保留官名【我推的孩子】
                    sb.append(m.value)
                }
                last = m.range.last + 1
            }
            sb.append(stem, last, stem.length)
            working = sb.toString()
        }

        val rawOutside = bracketRegex.replace(working, " ")
        val cleanedOutside = cleanOutsideTitleFragment(rawOutside)
        val hasOutside = hasMeaningfulTitleChars(cleanedOutside)

        val matches = bracketRegex.findAll(working).toList()
        val rescuedTitles = mutableListOf<String>()
        matches.forEachIndexed { idx, m ->
            val inner = m.groupValues[1].trim()
            when (classifyBracket(inner, isFirst = idx == 0, hasOutsideText = hasOutside)) {
                BracketKind.YEAR -> if (yearHint == null) yearHint = inner.toIntOrNull()
                BracketKind.SEASON -> {
                    val (s, fin) = extractSeasonFromSegment(inner)
                    if (seasonHint == null && s != null) seasonHint = s
                    if (partHint == null) partHint = extractPartHint(inner)
                    if (fin) isFinal = true
                }
                BracketKind.MEDIA_FORM -> {
                    val f = detectFormFromText(inner, allowMixedTvMovie = true)
                    if (formHint == MediaFormHint.UNKNOWN && f != MediaFormHint.UNKNOWN) formHint = f
                }
                BracketKind.TITLE_CANDIDATE -> rescuedTitles += inner
                BracketKind.RELEASE_TAG, BracketKind.EPISODE, BracketKind.CRC -> Unit
            }
        }

        var extraTitles: List<String> = emptyList()
        val chosenTitle = when {
            hasOutside -> cleanedOutside
            rescuedTitles.isNotEmpty() -> {
                val filtered = if (rescuedTitles.size > 1 &&
                    rescuedTitles.first().none { it in '\u4E00'..'\u9FFF' } &&
                    rescuedTitles.first().length <= 24
                ) {
                    rescuedTitles.drop(1)
                } else {
                    rescuedTitles
                }
                val cleaned = filtered.map(::cleanOutsideTitleFragment).filter { it.isNotEmpty() }
                if (cleaned.size > 1) {
                    extraTitles = cleaned.drop(1)
                }
                cleaned.firstOrNull().orEmpty()
            }
            else -> ""
        }

        if (chosenTitle.isNotEmpty()) {
            val (s, fin) = extractSeasonFromSegment(chosenTitle)
            if (seasonHint == null && s != null) seasonHint = s
            if (partHint == null) partHint = extractPartHint(chosenTitle)
            if (fin) isFinal = true
            if (formHint == MediaFormHint.UNKNOWN) {
                formHint = detectFormFromText(chosenTitle, allowMixedTvMovie = true)
            }
        }
        return ParsedFileName(
            title = chosenTitle,
            extraTitles = extraTitles,
            seasonHint = seasonHint,
            partHint = partHint,
            isFinalSeason = isFinal,
            mediaFormHint = formHint,
            yearHint = yearHint,
        )
    }

    private fun cleanOutsideTitleFragment(raw: String): String {
        var s = raw
        s = cutEpisodeTailRegex.replace(s, "")
        s = cutTechTailRegex.replace(s, "")
        s = s.replace('_', ' ')
        s = multiSpaceRegex.replace(s, " ").trim()
        // 去除前导孤立集号（如 `01 标题` -> `标题`）
        val leadNum = Regex("""^0?\d{1,3}(?:v\d+)?\s+(?:-\s*)?""").find(s)
        if (leadNum != null) {
            val rest = s.substring(leadNum.range.last + 1).trim()
            if (hasMeaningfulTitleChars(rest)) s = rest
        }
        s = trailingBareEpRegex.replace(s, "")
        s = s.trim(' ', '-', '·', '.')
        // 清理结尾残留年份括号 `(2023)`
        s = Regex("""\s*\((?:19[6-9]\d|20[0-3]\d)\)\s*$""").replace(s, "").trim()
        return s
    }

    private fun isSeasonOrFormSubfolder(cleanSeg: String): Boolean {
        val folded = foldCjkVariants(cleanSeg)
        val lower = folded.lowercase()
        if (lower in setOf("ova", "oad", "sp", "special", "specials", "特典", "剧场版", "新剧场版", "tv", "tv版", "旧tv+剧场版", "正片")) {
            return true
        }
        if (folded.contains("剧场版") && folded.length <= 12) return true
        val (sNum, isFin) = extractSeasonFromSegment(folded)
        if (sNum != null || isFin) {
            // `第三季 游郭篇`、`第二季 双月骑士`、`第二季`、`Season 2`、`最终季` 均为季/篇章子目录
            val prefixStripped = seasonSubfolderRegex.find(folded)?.range?.first ?: -1
            if (prefixStripped <= 2) return true
        }
        if (extractPartHint(folded) != null) {
            val partStart = partSegmentRegex.find(folded)?.range?.first ?: -1
            if (partStart <= 2) return true
        }
        return false
    }

    private fun extractArcSubtitleFromSubfolder(cleanSeg: String): String? {
        var remainder = seasonSubfolderRegex.replace(cleanSeg, " ")
        remainder = partSegmentRegex.replace(remainder, " ")
        remainder = Regex("""(?i)(?:旧?tv|剧场版|劇場版|新剧场版|ova|oad|sp|specials?|特典|\+)""").replace(remainder, " ")
        remainder = multiSpaceRegex.replace(remainder, " ").trim(' ', '-', '_', '·', '(', ')', '（', '）')
        if (remainder.isEmpty()) return null
        if (!hasMeaningfulTitleChars(remainder)) return null
        // 排除纯描述词
        val lower = foldCjkVariants(remainder).lowercase()
        if (lower in setOf("合集", "全集", "正片", "完结", "高清", "蓝光", "未删减")) return null
        return remainder
    }

    private fun generateTitleAliases(title: String): List<String> {
        val result = LinkedHashSet<String>()
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return emptyList()
        result += trimmed

        // 版本号剥离（如 1.11 / 2.22 / 3.0+1.01）
        val withoutVersion = versionTokenRegex.replace(trimmed, "").let { multiSpaceRegex.replace(it, " ").trim() }
        val withoutAcronymAndVersion = gluedAcronymPrefixRegex.replace(withoutVersion, "").trim()
        val withoutAcronym = gluedAcronymPrefixRegex.replace(trimmed, "").trim()

        if (withoutAcronymAndVersion.isNotEmpty() && withoutAcronymAndVersion != trimmed) {
            result += withoutAcronymAndVersion
        }
        if (withoutVersion.isNotEmpty() && withoutVersion != trimmed) {
            result += withoutVersion
        }
        if (withoutAcronym.isNotEmpty() && withoutAcronym != trimmed) {
            result += withoutAcronym
        }
        // 保护【我推的孩子】的同时补充去括号别名供宽松检索兜底
        if (trimmed.startsWith("【") && trimmed.endsWith("】") && trimmed.length > 2) {
            result += trimmed.substring(1, trimmed.length - 1).trim()
        }
        return result.toList()
    }

    private fun titleOverlapRatio(a: String, b: String): Double {
        val na = normalizeForMatch(a)
        val nb = normalizeForMatch(b)
        if (na.isEmpty() || nb.isEmpty()) return 0.0
        if (na == nb) return 1.0
        val shorter = if (na.length <= nb.length) na else nb
        val longer = if (na.length <= nb.length) nb else na
        if (longer.contains(shorter)) return shorter.length.toDouble() / longer.length.toDouble()
        val setA = na.toSet()
        val setB = nb.toSet()
        val common = setA.count { it in setB }
        return common.toDouble() / maxOf(setA.size, setB.size).toDouble()
    }

    fun parse(
        fileName: String,
        logicalPath: String = "",
        siblingFileNames: List<String> = emptyList(),
    ): MediaIdentitySignals {
        val effectiveFileName = fileName.trim().ifEmpty {
            logicalPath.replace('\\', '/').substringAfterLast('/').trim()
        }
        val cleanPath = logicalPath.replace('\\', '/').replace(Regex("/+"), "/").trim('/')
        val allSegments = if (cleanPath.isEmpty()) emptyList() else cleanPath.split('/').filter { it.isNotBlank() }
        val parentSegments = if (allSegments.size >= 2) allSegments.dropLast(1) else emptyList()
        val normalizedParentDir = parentSegments.joinToString("/")

        // 1. 顶级库类别检测（深度更近的显式分类优先）
        var categoryHint = MediaCategoryHint.AUTO
        for (seg in parentSegments) {
            val lower = foldCjkVariants(stripSafeOrdinalPrefix(seg)).lowercase()
            when {
                lower in animeCategoryFolders -> categoryHint = MediaCategoryHint.ANIME
                lower in realCategoryFolders -> categoryHint = MediaCategoryHint.REAL
                lower in movieCategoryFolders -> categoryHint = MediaCategoryHint.MOVIE
            }
        }

        // 2. 以最后一个基建/顶级库目录为硬边界，仅保留边界之后的子目录（绝不越过「动画/电影/media」向上抓取 /tmp/tmpXXX 或 /volume1 等宿主机路径！）
        var lastBoundaryIdx = -1
        for (i in parentSegments.indices) {
            val lower = foldCjkVariants(stripSafeOrdinalPrefix(parentSegments[i])).lowercase()
            if (lower in infraSegments ||
                lower in animeCategoryFolders ||
                lower in realCategoryFolders ||
                lower in movieCategoryFolders
            ) {
                lastBoundaryIdx = i
            }
        }
        val meaningfulParents = if (lastBoundaryIdx >= 0) {
            parentSegments.subList(lastBoundaryIdx + 1, parentSegments.size)
        } else {
            parentSegments
        }

        val leafParentClean = parentSegments.lastOrNull()?.let { foldCjkVariants(stripSafeOrdinalPrefix(it)).lowercase() }.orEmpty()
        val isGenericFolder = parentSegments.isEmpty() ||
            meaningfulParents.isEmpty() ||
            leafParentClean in genericFolderNames

        // 3. 解析文件名自身信号
        val parsedFile = parseFileNameCore(effectiveFileName)
        val specialInfo = EpisodeNumberExtractor.extractSpecialInfo(effectiveFileName)
        val episodeDecimalHint = EpisodeNumberExtractor.extractFractionalEpisode(effectiveFileName)
        val episodeHint = if (specialInfo != null || episodeDecimalHint != null) {
            null
        } else {
            EpisodeNumberExtractor.extractEpisode(effectiveFileName)
        }

        var seriesRoot = ""
        var arcSubtitle: String? = null
        var seasonHint = parsedFile.seasonHint
        var partHint = parsedFile.partHint
        var isFinalSeason = parsedFile.isFinalSeason
        var mediaFormHint = when {
            specialInfo != null && (specialInfo.kind == "OVA" || specialInfo.kind == "OAD") -> MediaFormHint.OVA
            specialInfo != null -> MediaFormHint.SP
            else -> parsedFile.mediaFormHint
        }
        var yearHint = parsedFile.yearHint

        if (meaningfulParents.isNotEmpty()) {
            val nearestRaw = meaningfulParents.last()
            val nearest = stripSafeOrdinalPrefix(nearestRaw)
            if (yearHint == null) yearHint = extractYear(nearest)

            if (isSeasonOrFormSubfolder(nearest)) {
                val (sNum, isFin) = extractSeasonFromSegment(nearest)
                if (seasonHint == null && sNum != null) seasonHint = sNum
                if (partHint == null) partHint = extractPartHint(nearest)
                if (isFin) isFinalSeason = true
                if (mediaFormHint == MediaFormHint.UNKNOWN) {
                    mediaFormHint = detectFormFromText(nearest, allowMixedTvMovie = false)
                }
                arcSubtitle = extractArcSubtitleFromSubfolder(nearest)
                if (meaningfulParents.size >= 2) {
                    val gp = stripSafeOrdinalPrefix(meaningfulParents[meaningfulParents.size - 2])
                    if (yearHint == null) yearHint = extractYear(gp)
                    val (gpSeason, gpFin) = extractSeasonFromSegment(gp)
                    if (seasonHint == null && gpSeason != null) seasonHint = gpSeason
                    if (gpFin) isFinalSeason = true
                    seriesRoot = cleanOutsideTitleFragment(gp)
                }
            } else {
                val cleanNearest = cleanOutsideTitleFragment(nearest)
                val (sNum, isFin) = extractSeasonFromSegment(nearest)
                if (seasonHint == null && sNum != null) seasonHint = sNum
                if (partHint == null) partHint = extractPartHint(nearest)
                if (isFin) isFinalSeason = true
                if (mediaFormHint == MediaFormHint.UNKNOWN) {
                    mediaFormHint = detectFormFromText(nearest, allowMixedTvMovie = false)
                }
                seriesRoot = cleanNearest
            }
        }

        if (seriesRoot.isEmpty()) {
            seriesRoot = parsedFile.title
        }

        // 若目录类别明确为 MOVIE 且无集号且未标形态，则形态为 MOVIE
        if (mediaFormHint == MediaFormHint.UNKNOWN && categoryHint == MediaCategoryHint.MOVIE && episodeHint == null) {
            mediaFormHint = MediaFormHint.MOVIE
        }

        // 4. 统计同目录常规视频并检测异构目录
        var regularCount = 0
        var minEp: Int? = null
        var maxEp: Int? = null
        val siblingCoreTitles = mutableListOf<String>()
        val siblingEpSet = LinkedHashSet<Int>()

        for (sib in siblingFileNames) {
            val trimmed = sib.trim()
            if (trimmed.isEmpty()) continue
            if (extraFileRegex.containsMatchIn(trimmed)) continue
            regularCount++
            val ep = EpisodeNumberExtractor.extractEpisode(trimmed)
            if (ep != null) {
                siblingEpSet += ep
                if (minEp == null || ep < minEp) minEp = ep
                if (maxEp == null || ep > maxEp) maxEp = ep
            }
            val sibCore = parseFileNameCore(trimmed).title
            if (sibCore.isNotEmpty()) {
                siblingCoreTitles += sibCore
            }
        }

        val distinctTitles = siblingCoreTitles
            .map { normalizeForMatch(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        var lowOverlapPairFound = false
        if (distinctTitles.size >= 2) {
            val first = siblingCoreTitles.first()
            for (other in siblingCoreTitles.drop(1)) {
                if (normalizeForMatch(other) == normalizeForMatch(first)) continue
                if (titleOverlapRatio(first, other) < 0.55) {
                    lowOverlapPairFound = true
                    break
                }
            }
        }
        val isHeterogeneousFolder = (lowOverlapPairFound && siblingEpSet.size < 3) ||
            (distinctTitles.size >= 2 && siblingEpSet.isEmpty())

        // 5. 生成有序去重多查询候选（上限 5 条）
        val queries = LinkedHashSet<String>()
        fun addQuery(q: String?) {
            val t = q?.trim().orEmpty()
            if (t.isNotEmpty() && queries.size < 5) {
                queries += t
            }
        }

        val fileAliases = (generateTitleAliases(parsedFile.title) + parsedFile.extraTitles).distinct()
        val rootAliases = generateTitleAliases(seriesRoot)
        val rootPrimary = rootAliases.firstOrNull().orEmpty()

        when {
            mediaFormHint == MediaFormHint.MOVIE && fileAliases.isNotEmpty() -> {
                fileAliases.forEach(::addQuery)
                if (rootPrimary.isNotEmpty() && normalizeForMatch(rootPrimary) != normalizeForMatch(fileAliases.first())) {
                    if (!arcSubtitle.isNullOrBlank()) addQuery("$rootPrimary $arcSubtitle")
                    addQuery("$rootPrimary 剧场版")
                    addQuery(rootPrimary)
                }
            }
            rootPrimary.isNotEmpty() && !arcSubtitle.isNullOrBlank() -> {
                addQuery("$rootPrimary $arcSubtitle")
                if (isFinalSeason) {
                    addQuery("$rootPrimary 最终季")
                } else if (seasonHint != null && seasonHint > 1) {
                    addQuery("$rootPrimary 第${seasonHint}季")
                }
                rootAliases.forEach(::addQuery)
                fileAliases.forEach(::addQuery)
            }
            rootPrimary.isNotEmpty() && (isFinalSeason || (seasonHint != null && seasonHint > 1) || (partHint != null && partHint > 1)) -> {
                if (isFinalSeason) {
                    addQuery("$rootPrimary 最终季")
                }
                if (seasonHint != null && seasonHint > 1 && partHint != null && partHint > 1) {
                    addQuery("$rootPrimary 第${seasonHint}季 Part $partHint")
                }
                if (seasonHint != null && seasonHint > 1) {
                    addQuery("$rootPrimary 第${seasonHint}季")
                }
                if (partHint != null && partHint > 1 && (seasonHint == null || seasonHint <= 1)) {
                    addQuery("$rootPrimary Part $partHint")
                }
                rootAliases.forEach(::addQuery)
                fileAliases.forEach(::addQuery)
            }
            else -> {
                rootAliases.forEach(::addQuery)
                fileAliases.forEach(::addQuery)
            }
        }

        return MediaIdentitySignals(
            fileName = effectiveFileName,
            logicalPath = cleanPath,
            categoryHint = categoryHint,
            mediaFormHint = mediaFormHint,
            seriesRoot = seriesRoot,
            arcSubtitle = arcSubtitle,
            seasonHint = seasonHint,
            isFinalSeason = isFinalSeason,
            episodeHint = episodeHint,
            yearHint = yearHint,
            queryCandidates = queries.toList(),
            regularSiblingCount = regularCount,
            siblingMinEpisode = minEp,
            siblingMaxEpisode = maxEp,
            isHeterogeneousFolder = isHeterogeneousFolder,
            normalizedParentDir = normalizedParentDir,
            isGenericFolder = isGenericFolder,
            partHint = partHint,
            isSpecial = specialInfo != null,
            specialIndex = specialInfo?.index,
            episodeDecimalHint = episodeDecimalHint,
        )
    }

    /** 从作品标题提取显式季数（含中/英/日季标、Unicode 与严格大写 ASCII 罗马数字 II/III/IV）。 */
    fun extractExplicitSeason(title: String): Int? {
        val patterns = listOf(
            Regex("(?i)\\bseason\\s*[-_. ]*(\\d{1,2})\\b"),
            Regex("(?i)\\b(\\d{1,2})(?:st|nd|rd|th)\\s+season\\b"),
            Regex("(?i)(?:^|[\\s._-])s(\\d{1,2})(?:$|[\\s._-])"),
            Regex("第\\s*(\\d{1,2})\\s*[季期]"),
            Regex("(?:^|[\\s\\u4E00-\\u9FFF\\u3040-\\u30FF._-])(\\d{1,2})\\s*期"),
        )
        patterns.asSequence()
            .mapNotNull { pattern -> pattern.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            .firstOrNull { it > 0 }
            ?.let { return it }
        val chinese = Regex("第\\s*([一二三四五六七八九十两]{1,3})\\s*[季期]")
            .find(title)
            ?.groupValues
            ?.getOrNull(1)
        chinese?.let(::parseChineseSeasonNumber)?.let { return it }
        Regex("(?i)\\bs\\s*(\\d{1,2})\\b").find(title)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
            ?.let { return it }
        for (ch in title) {
            when (ch) {
                '\u2161' -> return 2
                '\u2162' -> return 3
                '\u2163' -> return 4
            }
        }
        val romanMatch = Regex("(?:^|[\\s._\\-:：/])(II|III|IV)(?:$|[\\s._\\-:：/\\[【(（])").find(title)
        if (romanMatch != null) {
            val before = title.substring(0, romanMatch.range.first)
            if (!Regex("(?i)(?:part|cour)[\\s._\\-:：/]*$").containsMatchIn(before)) {
                return when (romanMatch.groupValues[1]) {
                    "II" -> 2
                    "III" -> 3
                    "IV" -> 4
                    else -> null
                }
            }
        }
        return null
    }

    private fun parseChineseSeasonNumber(value: String): Int? {
        fun digit(char: Char): Int? = when (char) {
            '一' -> 1
            '二', '两' -> 2
            '三' -> 3
            '四' -> 4
            '五' -> 5
            '六' -> 6
            '七' -> 7
            '八' -> 8
            '九' -> 9
            else -> null
        }
        val tenIndex = value.indexOf('十')
        return if (tenIndex >= 0) {
            val tens = value.getOrNull(tenIndex - 1)?.let(::digit) ?: 1
            val ones = value.getOrNull(tenIndex + 1)?.let(::digit) ?: 0
            (tens * 10 + ones).takeIf { it in 1..99 }
        } else {
            value.singleOrNull()?.let(::digit)
        }
    }

    /** 将原始文件名清洗为简洁搜索关键词（去除媒体扩展名、括号标签、分辨率与集数尾缀）。 */
    fun cleanSearchKeyword(fileName: String): String {
        var s = if (lastSegmentIsKnownCleanExtension(fileName)) fileName.substringBeforeLast('.') else fileName
        s = Regex("\\[[^\\]]*\\]").replace(s, " ")
        s = Regex("【[^】]*】").replace(s, " ")
        s = Regex("(?i)\\d{3,4}p|\\b4k\\b|\\b\\d{2,3}fps\\b").replace(s, " ")
        val epMarker = Regex("(?i)S\\d{1,2}\\s*E\\d{1,3}|(?i)\\bEP?\\s*\\d{1,3}\\b|第\\s*\\d{1,3}\\s*[话話集]|[-\\s]\\d{1,3}\\b")
        val cut = epMarker.find(s)?.range?.first ?: s.length
        s = s.substring(0, cut)
        s = s.replace(Regex("[-_·]"), " ").replace(Regex("\\s+"), " ").trim()
        return if (s.length > 40) s.take(40).trim() else s
    }

    private fun lastSegmentIsKnownCleanExtension(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return false
        return name.substring(dot + 1).lowercase() in CLEAN_KEYWORD_EXTENSIONS
    }

    private val CLEAN_KEYWORD_EXTENSIONS = setOf(
        "mkv", "mp4", "avi", "ts", "m2ts", "webm", "flv", "mov", "wmv", "rmvb", "rm", "m4v", "mpg", "mpeg", "3gp",
    )
}
