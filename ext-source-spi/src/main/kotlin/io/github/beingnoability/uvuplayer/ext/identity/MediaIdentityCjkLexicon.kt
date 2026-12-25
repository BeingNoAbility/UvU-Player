package io.github.beingnoability.uvuplayer.ext.identity

/**
 * Pure CJK lexicon and numeral/variant tables used by [MediaIdentityParser], [EpisodeNumberExtractor],
 * and pure-JVM external sources for title normalization, form detection, and query generation.
 */
public object MediaIdentityCjkLexicon {
    public const val MOVIE_TERM: String = "剧场版"
    public const val FINAL_SEASON_TERM: String = "最终季"
    public const val FINALE_ARC_TERM: String = "完结篇"
    public const val ORDINAL_PREFIX_DI: String = "第"
    public const val SEASON_UNIT: String = "季"

    /** 繁简与日文新字体轻量化共享折叠表（Kotlin/Go 逐字一致，仅用于比对/评分，不破坏原始搜索词）。 */
    internal val cjkFoldTable: Map<Char, Char> = mapOf(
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

    internal val animeCategoryFolders: Set<String> = setOf(
        "动画", "动漫", "番剧", "新番", "国漫", "日漫", "里番", "anime", "animation", "bangumi", "cartoon", "donghua",
    )

    internal val realCategoryFolders: Set<String> = setOf(
        "电视剧", "剧集", "日剧", "美剧", "韩剧", "国产剧", "英剧", "港剧", "台剧", "纪录片", "综艺", "真人",
        "tv shows", "tv", "series", "drama", "dorama", "documentary",
    )

    internal val movieCategoryFolders: Set<String> = setOf(
        "电影", "影片", "剧场版合集", "movie", "movies", "film", "films",
    )

    internal val extraGenericFolderTerms: Set<String> = setOf(
        "视频", "下载", "合集", "剧场版", "新剧场版", "ova", "oad", "sp", "specials", "special", "特典", "tv", "tv版", "正片",
    )

    internal val cjkTechTokens: Set<String> = setOf(
        "简日", "繁日", "简中", "繁中", "简体", "繁体", "双语", "简繁", "内嵌", "内封", "外挂", "字幕", "无字", "生肉", "熟肉", "压制", "重制", "修复", "高码", "高帧",
        "桜都字幕组", "樱都字幕组", "漫猫字幕组", "澄空学园", "诸神字幕组", "幻樱字幕组", "极影字幕社",
        "千夏字幕组", "悠哈璃羽字幕社", "喵萌奶茶屋", "北宇治字幕组", "星空字幕组", "风车字幕组",
        "轻之国度", "雪飘工作室", "天香字幕社", "动漫国字幕组", "霜庭云花sub", "织梦字幕组",
    )

    internal val seasonOrFormSubfolderTerms: Set<String> = setOf(
        "ova", "oad", "sp", "special", "specials", "特典", "剧场版", "新剧场版", "tv", "tv版", "旧tv+剧场版", "正片",
    )

    internal val descriptiveSubfolderTerms: Set<String> = setOf(
        "合集", "全集", "正片", "完结", "高清", "蓝光", "未删减",
    )

    internal fun isCjkIdeograph(ch: Char): Boolean = ch in '\u4E00'..'\u9FFF'

    internal fun isCjkScriptChar(ch: Char): Boolean =
        ch in '\u4E00'..'\u9FFF' || ch in '\u3040'..'\u30FF' || ch in '\uAC00'..'\uD7AF'

    internal fun parseCjkDigit(token: String): Int? = when (token.trim()) {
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

    internal fun parseChineseSeasonNumber(value: String): Int? {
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

    internal fun isFinalSeasonText(folded: String): Boolean =
        folded.contains(FINAL_SEASON_TERM) || folded.contains(FINALE_ARC_TERM)

    internal fun parseCjkPartDirection(token: String): Int? = when (token) {
        "上", "前" -> 1
        "下", "后", "後" -> 2
        else -> null
    }

    internal fun formatMovieQuery(rootPrimary: String): String = "$rootPrimary $MOVIE_TERM"

    internal fun formatFinalSeasonQuery(rootPrimary: String): String = "$rootPrimary $FINAL_SEASON_TERM"

    internal fun formatSeasonQuery(rootPrimary: String, season: Int): String =
        "$rootPrimary $ORDINAL_PREFIX_DI$season$SEASON_UNIT"

    internal fun formatSeasonPartQuery(rootPrimary: String, season: Int, part: Int): String =
        "$rootPrimary $ORDINAL_PREFIX_DI$season$SEASON_UNIT Part $part"
}
