package extract

import (
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"unicode"
)

type MediaCategoryHint string

const (
	CategoryAnime MediaCategoryHint = "ANIME"
	CategoryReal  MediaCategoryHint = "REAL"
	CategoryMovie MediaCategoryHint = "MOVIE"
	CategoryAuto  MediaCategoryHint = "AUTO"
)

func (c MediaCategoryHint) PrimaryBangumiTypes() []int {
	switch c {
	case CategoryAnime:
		return []int{2}
	case CategoryReal:
		return []int{6}
	case CategoryMovie:
		return []int{2, 6}
	default:
		return []int{2}
	}
}

type MediaFormHint string

const (
	FormTV      MediaFormHint = "TV"
	FormMovie   MediaFormHint = "MOVIE"
	FormOVA     MediaFormHint = "OVA"
	FormSP      MediaFormHint = "SP"
	FormUnknown MediaFormHint = "UNKNOWN"
)

type MediaIdentitySignals struct {
	FileName              string            `json:"fileName"`
	LogicalPath           string            `json:"logicalPath"`
	CategoryHint          MediaCategoryHint `json:"categoryHint"`
	MediaFormHint         MediaFormHint     `json:"mediaFormHint"`
	SeriesRoot            string            `json:"seriesRoot"`
	ArcSubtitle           *string           `json:"arcSubtitle"`
	SeasonHint            *int              `json:"seasonHint"`
	IsFinalSeason         bool              `json:"isFinalSeason"`
	EpisodeHint           *int              `json:"episodeHint"`
	YearHint              *int              `json:"yearHint"`
	QueryCandidates       []string          `json:"queryCandidates"`
	RegularSiblingCount   int               `json:"regularSiblingCount"`
	SiblingMinEpisode     *int              `json:"siblingMinEpisode"`
	SiblingMaxEpisode     *int              `json:"siblingMaxEpisode"`
	IsHeterogeneousFolder bool              `json:"isHeterogeneousFolder"`
	NormalizedParentDir   string            `json:"normalizedParentDir"`
	IsGenericFolder       bool              `json:"isGenericFolder"`
	PartHint              *int              `json:"partHint,omitempty"`
	IsSpecial             bool              `json:"isSpecial"`
	SpecialIndex          *int              `json:"specialIndex,omitempty"`
	EpisodeDecimalHint    *float64          `json:"episodeDecimalHint,omitempty"`
}

func FoldCjkVariants(input string) string {
	if input == "" {
		return input
	}
	var sb strings.Builder
	sb.Grow(len(input))
	for _, r := range input {
		if r >= 0xFF01 && r <= 0xFF5E {
			sb.WriteRune(r - 0xFEE0)
		} else if r == 0x3000 {
			sb.WriteByte(' ')
		} else if mapped, ok := cjkFoldTable[r]; ok {
			sb.WriteRune(mapped)
		} else {
			sb.WriteRune(r)
		}
	}
	return sb.String()
}

func NormalizeForMatch(input string) string {
	folded := strings.ToLower(FoldCjkVariants(input))
	var sb strings.Builder
	sb.Grow(len(folded))
	for _, r := range folded {
		if unicode.IsLetter(r) || unicode.IsDigit(r) || isCjkRune(r) {
			sb.WriteRune(r)
		}
	}
	return sb.String()
}

var (
	animeCategoryFolders = toStringSet(
		"动画", "动漫", "番剧", "新番", "国漫", "日漫", "里番", "anime", "animation", "bangumi", "cartoon", "donghua",
	)
	realCategoryFolders = toStringSet(
		"电视剧", "剧集", "日剧", "美剧", "韩剧", "国产剧", "英剧", "港剧", "台剧", "纪录片", "综艺", "真人",
		"tv shows", "tv", "series", "drama", "dorama", "documentary",
	)
	movieCategoryFolders = toStringSet(
		"电影", "影片", "剧场版合集", "movie", "movies", "film", "films",
	)
	infraSegments = toStringSet(
		"openlist", "alist", "dav", "webdav", "media", "video", "videos", "downloads", "download",
		"dcim", "shared", "share", "nas", "mnt", "storage", "emulated", "0", "local", "root", "tmp", "temp",
	)
	genericFolderNames = unionStringSets(
		animeCategoryFolders,
		realCategoryFolders,
		movieCategoryFolders,
		infraSegments,
		toStringSet("视频", "下载", "合集", "剧场版", "新剧场版", "ova", "oad", "sp", "specials", "special", "特典", "tv", "tv版", "正片"),
	)
	techSingleTokens = toStringSet(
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
)

var (
	reSigBracket        = regexp.MustCompile(`\[([^\[\]]+)\]`)
	reSigFullBracket    = regexp.MustCompile(`【([^【】]+)】`)
	reSigCrc            = regexp.MustCompile(`^[0-9A-Fa-f]{8}$`)
	reSigYearExact      = regexp.MustCompile(`^(19[6-9]\d|20[0-3]\d)$`)
	reSigYearAnywhere   = regexp.MustCompile(`(?:^|[\s(\[【.\-_])(19[6-9]\d|20[0-3]\d)(?:$|[\s)\]】.\-_])`)
	reSigEpBracket      = regexp.MustCompile(`(?i)^(?:EP?|第)?0*(\d{1,3})(?:\s*[-~]\s*\d{1,3})?(?:v\d+)?(?:集|话|話)?$`)
	reSigTechSplit      = regexp.MustCompile(`[\s_\-&+/,]+`)
	reSigSeasonSub      = regexp.MustCompile(`(?i)(?:第\s*([一二三四五六七八九十\d]{1,2})\s*[季部期]|Season\s*(\d{1,2})|\bS0?(\d{1,2})\b|最终季|最終季|Final(?:\s+Season)?|完结篇|完結篇)`)
	reSigPartSub        = regexp.MustCompile(`(?i)(?:\b(?:Part|Cour)\s*[-_. ]*([1-4]|IV|III|II|I)\b|第\s*([一二三四1-4])\s*(?:部分|クール)|(上|下)半季|(前|后|後)(?:篇|编|編)|(?:^|[\s._\-(\[【])(前|后|後)半(?:$|[\s._\-)\]】季篇]))`)
	reSigFinalSeason    = regexp.MustCompile(`(?i)\bfinal(?:\s+season)?\b`)
	reSigMovieKeyword   = regexp.MustCompile(`(?i)(?:剧场版|劇場版|新剧场版|新劇場版|电影版|電影版|\bthe\s+movie\b|\bmovie\b)`)
	reSigTvKeyword      = regexp.MustCompile(`(?i)(?:^|[^A-Za-z])tv(?:版|$|[^A-Za-z])`)
	reSigOvaKeyword     = regexp.MustCompile(`(?i)(?:\bova\b|\boad\b)`)
	reSigSpKeyword      = regexp.MustCompile(`(?i)(?:\bsp\d*\b|\bspecials?\b|特典|番外|特别篇|特別篇)`)
	reSigExtraFile      = regexp.MustCompile(`(?i)(?:^|[\s.\-_\[【(（])(?:ncop\d*|nced\d*|op\d*|ed\d*|pv\d*|cm\d*|menu\d*|menus|trailer|teaser|preview|creditless|interview|iv\d*|特典|预告|預告|花絮|映像特典|sp\d*|ova\d*|oad\d*|s00e\d+)(?:$|[\s.\-_\]】)）])`)
	reSigReleaseGroup   = regexp.MustCompile(`(?i)(?:字幕|压制|壓制|搬运|搬運|合集|工作室|学园|學園|sub|subs|raw|raws|team|studio|rip|fansub|house)$`)
	reSigVersionToken   = regexp.MustCompile(`\s*\d+\.\d+(?:\+\d+\.\d+)?`)
	reSigGluedAcronym   = regexp.MustCompile(`^([A-Za-z]{2,6})([\p{Han}])`)
	reSigCutTechTail    = regexp.MustCompile(`(?i)(?:[\s.\-_]+(?:2160p|1440p|1080p|720p|480p|4k|8k|hdr10\+?|hdr|dv|dovi|bdrip|webrip|web-?dl|remux|bluray|blu-?ray|x264|x265|hevc|avc|av1|10bit|hi10p|flac|aac|ddp|truehd|atmos).*$)`)
	reSigCutEpisodeTail = regexp.MustCompile(`(?i)(?:(?:^|[\s.\-_]+)(?:S\d{1,2}\s*E\d{1,3}(?:\.5)?|S\d{1,2}\s+\d{1,3}|\bEP?\s*\d{1,3}(?:\.5)?\b|第\s*\d{1,3}(?:\.5)?\s*[话話集]|(?:SP|OVA|OAD)\s*\d{1,3}\b).*$)`)
	reSigLeadingEp      = regexp.MustCompile(`^0?\d{1,3}(?:v\d+)?\s+(?:-\s*)?`)
	reSigTrailingBareEp = regexp.MustCompile(`(?:\s+[-_]\s*\d{1,3}(?:\.5)?(?:v\d+)?|\s+\d{2,3}(?:\.5)?(?:v\d+)?)$`)
	reSigTrailingYear   = regexp.MustCompile(`\s*\((?:19[6-9]\d|20[0-3]\d)\)\s*$`)
	reSigArcStrip       = regexp.MustCompile(`(?i)(?:旧?tv|剧场版|劇場版|新剧场版|ova|oad|sp|specials?|特典|\+)`)
	reSigMultiSlash     = regexp.MustCompile(`/+`)
)

func toStringSet(items ...string) map[string]struct{} {
	m := make(map[string]struct{}, len(items))
	for _, item := range items {
		m[item] = struct{}{}
	}
	return m
}

func unionStringSets(sets ...map[string]struct{}) map[string]struct{} {
	out := make(map[string]struct{})
	for _, s := range sets {
		for k := range s {
			out[k] = struct{}{}
		}
	}
	return out
}

type bracketKind int

const (
	bkReleaseTag bracketKind = iota
	bkMediaForm
	bkSeason
	bkEpisode
	bkYear
	bkCrc
	bkTitleCandidate
)

func StripSafeOrdinalPrefix(segment string) string {
	trimmed := strings.TrimSpace(segment)
	dotIdx := strings.IndexByte(trimmed, '.')
	if dotIdx < 1 || dotIdx > 2 {
		return trimmed
	}
	for i := 0; i < dotIdx; i++ {
		if trimmed[i] < '0' || trimmed[i] > '9' {
			return trimmed
		}
	}
	if dotIdx+1 >= len(trimmed) {
		return trimmed
	}
	if trimmed[dotIdx+1] >= '0' && trimmed[dotIdx+1] <= '9' {
		return trimmed
	}
	return strings.TrimSpace(trimmed[dotIdx+1:])
}

func parseCjkOrDigitInt(token string) *int {
	t := strings.TrimSpace(token)
	if n, err := strconv.Atoi(t); err == nil {
		return &n
	}
	mapping := map[string]int{
		"一": 1, "二": 2, "三": 3, "四": 4, "五": 5,
		"六": 6, "七": 7, "八": 8, "九": 9, "十": 10,
	}
	if n, ok := mapping[t]; ok {
		return &n
	}
	return nil
}

func extractSeasonFromSegment(text string) (*int, bool) {
	folded := FoldCjkVariants(text)
	isFinal := strings.Contains(folded, "最终季") || strings.Contains(folded, "完结篇") || reSigFinalSeason.MatchString(folded)
	m := reSigSeasonSub.FindStringSubmatch(folded)
	var num *int
	for i := 1; i < len(m); i++ {
		if strings.TrimSpace(m[i]) != "" {
			num = parseCjkOrDigitInt(m[i])
			break
		}
	}
	return num, isFinal
}

func ExtractPartHint(text string) *int {
	folded := FoldCjkVariants(text)
	m := reSigPartSub.FindStringSubmatch(folded)
	if len(m) == 0 {
		return nil
	}
	if len(m) > 1 && strings.TrimSpace(m[1]) != "" {
		switch strings.ToUpper(strings.TrimSpace(m[1])) {
		case "1", "I":
			v := 1
			return &v
		case "2", "II":
			v := 2
			return &v
		case "3", "III":
			v := 3
			return &v
		case "4", "IV":
			v := 4
			return &v
		default:
			if n, err := strconv.Atoi(strings.TrimSpace(m[1])); err == nil {
				return &n
			}
		}
	}
	if len(m) > 2 && strings.TrimSpace(m[2]) != "" {
		return parseCjkOrDigitInt(m[2])
	}
	if len(m) > 3 && strings.TrimSpace(m[3]) != "" {
		if m[3] == "上" {
			v := 1
			return &v
		}
		if m[3] == "下" {
			v := 2
			return &v
		}
	}
	if len(m) > 4 && strings.TrimSpace(m[4]) != "" {
		if m[4] == "前" {
			v := 1
			return &v
		}
		if m[4] == "后" || m[4] == "後" {
			v := 2
			return &v
		}
	}
	if len(m) > 5 && strings.TrimSpace(m[5]) != "" {
		if m[5] == "前" {
			v := 1
			return &v
		}
		if m[5] == "后" || m[5] == "後" {
			v := 2
			return &v
		}
	}
	return nil
}

func extractYearFromText(text string) *int {
	if m := reSigYearAnywhere.FindStringSubmatch(text); len(m) >= 2 {
		if y, err := strconv.Atoi(m[1]); err == nil {
			return &y
		}
	}
	return nil
}

func detectFormFromText(text string, allowMixedTvMovie bool) MediaFormHint {
	folded := FoldCjkVariants(text)
	hasMovie := reSigMovieKeyword.MatchString(folded)
	hasTv := reSigTvKeyword.MatchString(folded)
	if hasMovie && hasTv && !allowMixedTvMovie {
		return FormUnknown
	}
	switch {
	case hasMovie:
		return FormMovie
	case reSigOvaKeyword.MatchString(folded):
		return FormOVA
	case reSigSpKeyword.MatchString(folded):
		return FormSP
	case hasTv:
		return FormTV
	default:
		return FormUnknown
	}
}

func hasHanRune(s string) bool {
	for _, r := range s {
		if r >= 0x4E00 && r <= 0x9FFF {
			return true
		}
	}
	return false
}

func runeLen(s string) int {
	return len([]rune(s))
}

func classifyBracket(inner string, isFirst bool, hasOutsideText bool) bracketKind {
	t := strings.TrimSpace(inner)
	if t == "" {
		return bkReleaseTag
	}
	if reSigCrc.MatchString(t) {
		return bkCrc
	}
	if reSigYearExact.MatchString(t) {
		return bkYear
	}
	if m := reSigEpBracket.FindStringSubmatch(t); len(m) >= 2 {
		if n, err := strconv.Atoi(m[1]); err == nil && n > 0 && n != 480 && n != 720 && n != 1080 && n != 2160 {
			return bkEpisode
		}
	}
	foldedLower := strings.ToLower(FoldCjkVariants(t))
	if _, ok := techSingleTokens[foldedLower]; ok {
		return bkReleaseTag
	}
	parts := reSigTechSplit.Split(foldedLower, -1)
	allTech := false
	for _, p := range parts {
		if p == "" {
			continue
		}
		allTech = true
		_, inTech := techSingleTokens[p]
		if !inTech && !reSigCrc.MatchString(p) && !reSigYearExact.MatchString(p) {
			allTech = false
			break
		}
	}
	if allTech {
		return bkReleaseTag
	}
	if reSigReleaseGroup.MatchString(foldedLower) && runeLen(t) <= 24 {
		return bkReleaseTag
	}
	sNum, isFin := extractSeasonFromSegment(t)
	partNum := ExtractPartHint(t)
	if (sNum != nil || isFin || partNum != nil) && runeLen(t) <= 18 {
		rem := strings.TrimSpace(reSigPartSub.ReplaceAllString(reSigSeasonSub.ReplaceAllString(FoldCjkVariants(t), ""), ""))
		if rem == "" {
			return bkSeason
		}
	}
	if runeLen(t) <= 16 && detectFormFromText(t, true) != FormUnknown {
		rem := reSigSpKeyword.ReplaceAllString(FoldCjkVariants(t), "")
		rem = reSigOvaKeyword.ReplaceAllString(rem, "")
		rem = reSigMovieKeyword.ReplaceAllString(rem, "")
		if strings.TrimSpace(rem) == "" {
			return bkMediaForm
		}
	}
	if isFirst && hasOutsideText && runeLen(t) <= 28 && !(hasHanRune(t) && runeLen(t) > 8) {
		return bkReleaseTag
	}
	return bkTitleCandidate
}

func hasMeaningfulTitleChars(text string) bool {
	asciiLetters := 0
	for _, r := range text {
		if isCjkRune(r) {
			return true
		}
		if (r >= 'A' && r <= 'Z') || (r >= 'a' && r <= 'z') {
			asciiLetters++
			if asciiLetters >= 2 {
				return true
			}
		}
	}
	return false
}

type parsedFileName struct {
	title         string
	extraTitles   []string
	seasonHint    *int
	partHint      *int
	isFinalSeason bool
	mediaFormHint MediaFormHint
	yearHint      *int
}

func cleanOutsideTitleFragment(raw string) string {
	s := reSigCutEpisodeTail.ReplaceAllString(raw, "")
	s = reSigCutTechTail.ReplaceAllString(s, "")
	s = strings.ReplaceAll(s, "_", " ")
	s = strings.TrimSpace(reWhitespace.ReplaceAllString(s, " "))
	if loc := reSigLeadingEp.FindStringIndex(s); loc != nil {
		rest := strings.TrimSpace(s[loc[1]:])
		if hasMeaningfulTitleChars(rest) {
			s = rest
		}
	}
	s = reSigTrailingBareEp.ReplaceAllString(s, "")
	s = strings.Trim(s, " -·.")
	s = strings.TrimSpace(reSigTrailingYear.ReplaceAllString(s, ""))
	return s
}

func parseFileNameCore(rawFileName string) parsedFileName {
	stem := strings.TrimSpace(stripKnownMediaExtension(rawFileName))
	if stem == "" {
		return parsedFileName{mediaFormHint: FormUnknown}
	}
	seasonHint := ExtractSeason(rawFileName)
	partHint := ExtractPartHint(stem)
	isFinal := false
	formHint := FormUnknown
	yearHint := extractYearFromText(stem)

	withoutSquare := reSigBracket.ReplaceAllString(stem, " ")
	withoutBoth := reSigFullBracket.ReplaceAllString(withoutSquare, " ")
	outsideHasMeaningful := hasMeaningfulTitleChars(
		reSigCutEpisodeTail.ReplaceAllString(reSigCutTechTail.ReplaceAllString(withoutBoth, ""), ""),
	)

	working := stem
	fullLocs := reSigFullBracket.FindAllStringSubmatchIndex(stem, -1)
	if len(fullLocs) > 0 {
		var sb strings.Builder
		last := 0
		for _, loc := range fullLocs {
			sb.WriteString(stem[last:loc[0]])
			inner := strings.TrimSpace(stem[loc[2]:loc[3]])
			looksLikeGroupOrTag := reSigReleaseGroup.MatchString(FoldCjkVariants(inner)) ||
				classifyBracket(inner, loc[0] == 0, false) == bkReleaseTag
			if outsideHasMeaningful && looksLikeGroupOrTag {
				sb.WriteByte(' ')
			} else {
				sb.WriteString(stem[loc[0]:loc[1]])
			}
			last = loc[1]
		}
		sb.WriteString(stem[last:])
		working = sb.String()
	}

	rawOutside := reSigBracket.ReplaceAllString(working, " ")
	cleanedOutside := cleanOutsideTitleFragment(rawOutside)
	hasOutside := hasMeaningfulTitleChars(cleanedOutside)

	matches := reSigBracket.FindAllStringSubmatch(working, -1)
	var rescuedTitles []string
	for idx, m := range matches {
		inner := strings.TrimSpace(m[1])
		switch classifyBracket(inner, idx == 0, hasOutside) {
		case bkYear:
			if yearHint == nil {
				if y, err := strconv.Atoi(inner); err == nil {
					yearHint = &y
				}
			}
		case bkSeason:
			s, fin := extractSeasonFromSegment(inner)
			if seasonHint == nil && s != nil {
				seasonHint = s
			}
			if partHint == nil {
				partHint = ExtractPartHint(inner)
			}
			if fin {
				isFinal = true
			}
		case bkMediaForm:
			f := detectFormFromText(inner, true)
			if formHint == FormUnknown && f != FormUnknown {
				formHint = f
			}
		case bkTitleCandidate:
			rescuedTitles = append(rescuedTitles, inner)
		}
	}

	chosenTitle := ""
	var extraTitles []string
	if hasOutside {
		chosenTitle = cleanedOutside
	} else if len(rescuedTitles) > 0 {
		filtered := rescuedTitles
		if len(rescuedTitles) > 1 && !hasHanRune(rescuedTitles[0]) && runeLen(rescuedTitles[0]) <= 24 {
			filtered = rescuedTitles[1:]
		}
		var cleaned []string
		for _, item := range filtered {
			if c := cleanOutsideTitleFragment(item); c != "" {
				cleaned = append(cleaned, c)
			}
		}
		if len(cleaned) > 0 {
			chosenTitle = cleaned[0]
			if len(cleaned) > 1 {
				extraTitles = cleaned[1:]
			}
		}
	}

	if chosenTitle != "" {
		s, fin := extractSeasonFromSegment(chosenTitle)
		if seasonHint == nil && s != nil {
			seasonHint = s
		}
		if partHint == nil {
			partHint = ExtractPartHint(chosenTitle)
		}
		if fin {
			isFinal = true
		}
		if formHint == FormUnknown {
			formHint = detectFormFromText(chosenTitle, true)
		}
	}
	return parsedFileName{
		title:         chosenTitle,
		extraTitles:   extraTitles,
		seasonHint:    seasonHint,
		partHint:      partHint,
		isFinalSeason: isFinal,
		mediaFormHint: formHint,
		yearHint:      yearHint,
	}
}

func isSeasonOrFormSubfolder(cleanSeg string) bool {
	folded := FoldCjkVariants(cleanSeg)
	lower := strings.ToLower(folded)
	switch lower {
	case "ova", "oad", "sp", "special", "specials", "特典", "剧场版", "新剧场版", "tv", "tv版", "旧tv+剧场版", "正片":
		return true
	}
	if strings.Contains(folded, "剧场版") && runeLen(folded) <= 12 {
		return true
	}
	sNum, isFin := extractSeasonFromSegment(folded)
	if sNum != nil || isFin {
		if loc := reSigSeasonSub.FindStringIndex(folded); loc != nil && runeLen(folded[:loc[0]]) <= 2 {
			return true
		}
	}
	if ExtractPartHint(folded) != nil {
		if loc := reSigPartSub.FindStringIndex(folded); loc != nil && runeLen(folded[:loc[0]]) <= 2 {
			return true
		}
	}
	return false
}

func extractArcSubtitleFromSubfolder(cleanSeg string) *string {
	rem := reSigSeasonSub.ReplaceAllString(cleanSeg, " ")
	rem = reSigPartSub.ReplaceAllString(rem, " ")
	rem = reSigArcStrip.ReplaceAllString(rem, " ")
	rem = strings.TrimSpace(reWhitespace.ReplaceAllString(rem, " "))
	rem = strings.Trim(rem, " -_·()（）")
	if rem == "" || !hasMeaningfulTitleChars(rem) {
		return nil
	}
	switch strings.ToLower(FoldCjkVariants(rem)) {
	case "合集", "全集", "正片", "完结", "高清", "蓝光", "未删减":
		return nil
	}
	return &rem
}

func generateTitleAliases(title string) []string {
	trimmed := strings.TrimSpace(title)
	if trimmed == "" {
		return nil
	}
	seen := make(map[string]struct{}, 4)
	var out []string
	add := func(s string) {
		s = strings.TrimSpace(s)
		if s == "" {
			return
		}
		if _, ok := seen[s]; ok {
			return
		}
		seen[s] = struct{}{}
		out = append(out, s)
	}
	add(trimmed)

	withoutVersion := strings.TrimSpace(reWhitespace.ReplaceAllString(reSigVersionToken.ReplaceAllString(trimmed, ""), " "))
	withoutAcronymAndVersion := strings.TrimSpace(reSigGluedAcronym.ReplaceAllString(withoutVersion, "$2"))
	withoutAcronym := strings.TrimSpace(reSigGluedAcronym.ReplaceAllString(trimmed, "$2"))

	if withoutAcronymAndVersion != "" && withoutAcronymAndVersion != trimmed {
		add(withoutAcronymAndVersion)
	}
	if withoutVersion != "" && withoutVersion != trimmed {
		add(withoutVersion)
	}
	if withoutAcronym != "" && withoutAcronym != trimmed {
		add(withoutAcronym)
	}
	if strings.HasPrefix(trimmed, "【") && strings.HasSuffix(trimmed, "】") && runeLen(trimmed) > 2 {
		runes := []rune(trimmed)
		add(strings.TrimSpace(string(runes[1 : len(runes)-1])))
	}
	return out
}

func titleOverlapRatio(a, b string) float64 {
	na := NormalizeForMatch(a)
	nb := NormalizeForMatch(b)
	if na == "" || nb == "" {
		return 0
	}
	if na == nb {
		return 1
	}
	ra, rb := []rune(na), []rune(nb)
	shorter, longer := na, nb
	if len(ra) > len(rb) {
		shorter, longer = nb, na
	}
	if strings.Contains(longer, shorter) {
		return float64(runeLen(shorter)) / float64(runeLen(longer))
	}
	setA := make(map[rune]struct{}, len(ra))
	for _, r := range ra {
		setA[r] = struct{}{}
	}
	setB := make(map[rune]struct{}, len(rb))
	for _, r := range rb {
		setB[r] = struct{}{}
	}
	common := 0
	for r := range setA {
		if _, ok := setB[r]; ok {
			common++
		}
	}
	maxLen := len(setA)
	if len(setB) > maxLen {
		maxLen = len(setB)
	}
	if maxLen == 0 {
		return 0
	}
	return float64(common) / float64(maxLen)
}

func ParseMediaIdentitySignals(fileName, logicalPath string, siblingFileNames []string) MediaIdentitySignals {
	effectiveFileName := strings.TrimSpace(fileName)
	if effectiveFileName == "" {
		slashed := strings.ReplaceAll(logicalPath, "\\", "/")
		if idx := strings.LastIndexByte(slashed, '/'); idx >= 0 {
			effectiveFileName = strings.TrimSpace(slashed[idx+1:])
		} else {
			effectiveFileName = strings.TrimSpace(slashed)
		}
	}
	cleanPath := strings.Trim(reSigMultiSlash.ReplaceAllString(strings.ReplaceAll(logicalPath, "\\", "/"), "/"), "/")
	var allSegments []string
	if cleanPath != "" {
		for _, seg := range strings.Split(cleanPath, "/") {
			if strings.TrimSpace(seg) != "" {
				allSegments = append(allSegments, seg)
			}
		}
	}
	var parentSegments []string
	if len(allSegments) >= 2 {
		parentSegments = allSegments[:len(allSegments)-1]
	}
	normalizedParentDir := strings.Join(parentSegments, "/")

	categoryHint := CategoryAuto
	for _, seg := range parentSegments {
		lower := strings.ToLower(FoldCjkVariants(StripSafeOrdinalPrefix(seg)))
		if _, ok := animeCategoryFolders[lower]; ok {
			categoryHint = CategoryAnime
		} else if _, ok := realCategoryFolders[lower]; ok {
			categoryHint = CategoryReal
		} else if _, ok := movieCategoryFolders[lower]; ok {
			categoryHint = CategoryMovie
		}
	}

	lastBoundaryIdx := -1
	for i, seg := range parentSegments {
		lower := strings.ToLower(FoldCjkVariants(StripSafeOrdinalPrefix(seg)))
		_, isInfra := infraSegments[lower]
		_, isAnime := animeCategoryFolders[lower]
		_, isReal := realCategoryFolders[lower]
		_, isMovie := movieCategoryFolders[lower]
		if isInfra || isAnime || isReal || isMovie {
			lastBoundaryIdx = i
		}
	}
	var meaningfulParents []string
	if lastBoundaryIdx >= 0 {
		meaningfulParents = parentSegments[lastBoundaryIdx+1:]
	} else {
		meaningfulParents = parentSegments
	}

	leafParentClean := ""
	if len(parentSegments) > 0 {
		leafParentClean = strings.ToLower(FoldCjkVariants(StripSafeOrdinalPrefix(parentSegments[len(parentSegments)-1])))
	}
	_, leafIsGeneric := genericFolderNames[leafParentClean]
	isGenericFolder := len(parentSegments) == 0 || len(meaningfulParents) == 0 || leafIsGeneric

	parsedFile := parseFileNameCore(effectiveFileName)
	specialInfo := ExtractSpecialInfo(effectiveFileName)
	episodeDecimalHint := ExtractFractionalEpisode(effectiveFileName)
	var episodeHint *int
	if specialInfo == nil && episodeDecimalHint == nil {
		episodeHint = ExtractEpisode(effectiveFileName)
	}

	seriesRoot := ""
	var arcSubtitle *string
	seasonHint := parsedFile.seasonHint
	partHint := parsedFile.partHint
	isFinalSeason := parsedFile.isFinalSeason
	mediaFormHint := parsedFile.mediaFormHint
	if specialInfo != nil {
		if specialInfo.Kind == "OVA" || specialInfo.Kind == "OAD" {
			mediaFormHint = FormOVA
		} else {
			mediaFormHint = FormSP
		}
	}
	yearHint := parsedFile.yearHint

	if len(meaningfulParents) > 0 {
		nearest := StripSafeOrdinalPrefix(meaningfulParents[len(meaningfulParents)-1])
		if yearHint == nil {
			yearHint = extractYearFromText(nearest)
		}
		if isSeasonOrFormSubfolder(nearest) {
			sNum, isFin := extractSeasonFromSegment(nearest)
			if seasonHint == nil && sNum != nil {
				seasonHint = sNum
			}
			if partHint == nil {
				partHint = ExtractPartHint(nearest)
			}
			if isFin {
				isFinalSeason = true
			}
			if mediaFormHint == FormUnknown {
				mediaFormHint = detectFormFromText(nearest, false)
			}
			arcSubtitle = extractArcSubtitleFromSubfolder(nearest)
			if len(meaningfulParents) >= 2 {
				gp := StripSafeOrdinalPrefix(meaningfulParents[len(meaningfulParents)-2])
				if yearHint == nil {
					yearHint = extractYearFromText(gp)
				}
				gpSeason, gpFin := extractSeasonFromSegment(gp)
				if seasonHint == nil && gpSeason != nil {
					seasonHint = gpSeason
				}
				if gpFin {
					isFinalSeason = true
				}
				seriesRoot = cleanOutsideTitleFragment(gp)
			}
		} else {
			cleanNearest := cleanOutsideTitleFragment(nearest)
			sNum, isFin := extractSeasonFromSegment(nearest)
			if seasonHint == nil && sNum != nil {
				seasonHint = sNum
			}
			if partHint == nil {
				partHint = ExtractPartHint(nearest)
			}
			if isFin {
				isFinalSeason = true
			}
			if mediaFormHint == FormUnknown {
				mediaFormHint = detectFormFromText(nearest, false)
			}
			seriesRoot = cleanNearest
		}
	}

	if seriesRoot == "" {
		seriesRoot = parsedFile.title
	}
	if mediaFormHint == FormUnknown && categoryHint == CategoryMovie && episodeHint == nil {
		mediaFormHint = FormMovie
	}

	regularCount := 0
	var minEp, maxEp *int
	var siblingCoreTitles []string
	siblingEpSet := make(map[int]struct{})

	for _, sib := range siblingFileNames {
		trimmed := strings.TrimSpace(sib)
		if trimmed == "" || reSigExtraFile.MatchString(trimmed) {
			continue
		}
		regularCount++
		if ep := ExtractEpisode(trimmed); ep != nil {
			siblingEpSet[*ep] = struct{}{}
			if minEp == nil || *ep < *minEp {
				v := *ep
				minEp = &v
			}
			if maxEp == nil || *ep > *maxEp {
				v := *ep
				maxEp = &v
			}
		}
		if sibCore := parseFileNameCore(trimmed).title; sibCore != "" {
			siblingCoreTitles = append(siblingCoreTitles, sibCore)
		}
	}

	distinctSet := make(map[string]struct{})
	for _, t := range siblingCoreTitles {
		if norm := NormalizeForMatch(t); norm != "" {
			distinctSet[norm] = struct{}{}
		}
	}
	lowOverlapPairFound := false
	if len(distinctSet) >= 2 && len(siblingCoreTitles) >= 2 {
		first := siblingCoreTitles[0]
		firstNorm := NormalizeForMatch(first)
		for _, other := range siblingCoreTitles[1:] {
			if NormalizeForMatch(other) == firstNorm {
				continue
			}
			if titleOverlapRatio(first, other) < 0.55 {
				lowOverlapPairFound = true
				break
			}
		}
	}
	isHeterogeneousFolder := (lowOverlapPairFound && len(siblingEpSet) < 3) ||
		(len(distinctSet) >= 2 && len(siblingEpSet) == 0)

	queries := make([]string, 0, 5)
	querySeen := make(map[string]struct{}, 5)
	addQuery := func(q string) {
		t := strings.TrimSpace(q)
		if t == "" || len(queries) >= 5 {
			return
		}
		if _, ok := querySeen[t]; ok {
			return
		}
		querySeen[t] = struct{}{}
		queries = append(queries, t)
	}

	fileAliases := append([]string{}, generateTitleAliases(parsedFile.title)...)
	fileAliases = append(fileAliases, parsedFile.extraTitles...)
	rootAliases := generateTitleAliases(seriesRoot)
	rootPrimary := ""
	if len(rootAliases) > 0 {
		rootPrimary = rootAliases[0]
	}

	switch {
	case mediaFormHint == FormMovie && len(fileAliases) > 0:
		for _, a := range fileAliases {
			addQuery(a)
		}
		if rootPrimary != "" && NormalizeForMatch(rootPrimary) != NormalizeForMatch(fileAliases[0]) {
			if arcSubtitle != nil && strings.TrimSpace(*arcSubtitle) != "" {
				addQuery(rootPrimary + " " + *arcSubtitle)
			}
			addQuery(rootPrimary + " 剧场版")
			addQuery(rootPrimary)
		}
	case rootPrimary != "" && arcSubtitle != nil && strings.TrimSpace(*arcSubtitle) != "":
		addQuery(rootPrimary + " " + *arcSubtitle)
		if isFinalSeason {
			addQuery(rootPrimary + " 最终季")
		} else if seasonHint != nil && *seasonHint > 1 {
			addQuery(fmt.Sprintf("%s 第%d季", rootPrimary, *seasonHint))
		}
		for _, a := range rootAliases {
			addQuery(a)
		}
		for _, a := range fileAliases {
			addQuery(a)
		}
	case rootPrimary != "" && (isFinalSeason || (seasonHint != nil && *seasonHint > 1) || (partHint != nil && *partHint > 1)):
		if isFinalSeason {
			addQuery(rootPrimary + " 最终季")
		}
		if seasonHint != nil && *seasonHint > 1 && partHint != nil && *partHint > 1 {
			addQuery(fmt.Sprintf("%s 第%d季 Part %d", rootPrimary, *seasonHint, *partHint))
		}
		if seasonHint != nil && *seasonHint > 1 {
			addQuery(fmt.Sprintf("%s 第%d季", rootPrimary, *seasonHint))
		}
		if partHint != nil && *partHint > 1 && (seasonHint == nil || *seasonHint <= 1) {
			addQuery(fmt.Sprintf("%s Part %d", rootPrimary, *partHint))
		}
		for _, a := range rootAliases {
			addQuery(a)
		}
		for _, a := range fileAliases {
			addQuery(a)
		}
	default:
		for _, a := range rootAliases {
			addQuery(a)
		}
		for _, a := range fileAliases {
			addQuery(a)
		}
	}

	var specialIdx *int
	if specialInfo != nil {
		v := specialInfo.Index
		specialIdx = &v
	}
	return MediaIdentitySignals{
		FileName:              effectiveFileName,
		LogicalPath:           cleanPath,
		CategoryHint:          categoryHint,
		MediaFormHint:         mediaFormHint,
		SeriesRoot:            seriesRoot,
		ArcSubtitle:           arcSubtitle,
		SeasonHint:            seasonHint,
		IsFinalSeason:         isFinalSeason,
		EpisodeHint:           episodeHint,
		YearHint:              yearHint,
		QueryCandidates:       queries,
		RegularSiblingCount:   regularCount,
		SiblingMinEpisode:     minEp,
		SiblingMaxEpisode:     maxEp,
		IsHeterogeneousFolder: isHeterogeneousFolder,
		NormalizedParentDir:   normalizedParentDir,
		IsGenericFolder:       isGenericFolder,
		PartHint:              partHint,
		IsSpecial:             specialInfo != nil,
		SpecialIndex:          specialIdx,
		EpisodeDecimalHint:    episodeDecimalHint,
	}
}
