package extract

import (
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"unicode"
)

type SpecialEpisodeInfo struct {
	Kind  string
	Index int
}

var (
	reS00Exx               = regexp.MustCompile(`(?i)\bS00\s*E0*(\d{1,3})(?:v\d+)?`)
	reSpecialTagNum        = regexp.MustCompile(`(?i)(?:^|[\s.\-_\[【(（])(SP|OVA|OAD)\s*0*(\d{1,3})(?:v\d+)?`)
	reCjkSpecialNum        = regexp.MustCompile(`(?:特别篇|特別篇|番外篇?)\s*0*(\d{1,2})`)

	reFracSxxExx           = regexp.MustCompile(`(?i)S0*([1-9]\d?)\s*E(\d{1,3}\.5)(?:v\d+)?`)
	reFracCjkDi            = regexp.MustCompile(`第\s*(\d{1,3}\.5)\s*[话話集]`)
	reFracEpMarker         = regexp.MustCompile(`(?i)\bEP?\s*(\d{1,3}\.5)(?:v\d+)?`)
	reFracBracket          = regexp.MustCompile(`[\[【]\s*(\d{1,3}\.5)(?:v\d+)?\s*[\]】]`)
	reFracDelim            = regexp.MustCompile(`[\-_]\s*(\d{1,3}\.5)(?:v\d+)?\s*`)
	reFracBare             = regexp.MustCompile(`^\s*(\d{1,3}\.5)(?:v\d+)?\s*$`)
	reFracSpaceBracket     = regexp.MustCompile(`\s(\d{1,3}\.5)(?:v\d+)?\s*[\[【(（]`)

	reSxxExx               = regexp.MustCompile(`(?i)S(\d{1,2})\s*E(\d{1,3})`)
	reSeasonSpaceEp        = regexp.MustCompile(`(?i)\bS(\d{1,2})[\s._-]+(\d{1,3})(?:v\d+)?`)
	reCjkDi                = regexp.MustCompile(`第\s*(\d{1,3})\s*[话話集]`)
	reEpMarker             = regexp.MustCompile(`(?i)\bEP?\s*(\d{1,3})(?:v\d+)?`)
	reBracketRangeOrSingle = regexp.MustCompile(`[\[【]\s*(\d{1,3})(?:\s*[-~]\s*\d{1,3})?(?:v\d+)?\s*[\]】]`)
	reDelimNum             = regexp.MustCompile(`[\-_]\s*(\d{1,3})(?:v\d+)?\s*`)
	reBareNumeric          = regexp.MustCompile(`^\s*(\d{1,4})(?:v\d+)?\s*$`)
	reLeadingGroup         = regexp.MustCompile(`^\s*(?:\[[^\]]+\]|【[^】]+】)\s*`)
	reLeadingNumAfterGroup = regexp.MustCompile(`^(\d{2,3})(?:v\d+)?`)
	reLeadingZeroPadded    = regexp.MustCompile(`^(0\d{1,2})(?:v\d+)?(?:\s+|\s*[-_]\s*)`)
	reLeadingNumSpace      = regexp.MustCompile(`^(\d{1,3})(?:v\d+)?\s+`)
	reSpaceNumBracket      = regexp.MustCompile(`\s(\d{1,3})(?:v\d+)?\s*[\[【(（]`)
	reTrailingPaddedNum    = regexp.MustCompile(`\s(\d{2,3})(?:v\d+)?\s*$`)
	reNonEpPrefixWords     = regexp.MustCompile(`(?i)(?:part|cour|vol\.?|season|movie|film|no\.?|ver\.?|disc|cd|h\.?|x)\s*$`)

	reSquareTags     = regexp.MustCompile(`\[[^\]]*\]`)
	reFullSquareTags = regexp.MustCompile(`【[^】]*】`)
	reVideoTags      = regexp.MustCompile(`(?i)\d{3,4}p|\b4k\b|\b\d{2,3}fps\b`)
	reCutEpMarker    = regexp.MustCompile(`(?i)S\d{1,2}\s*E\d{1,3}|\bEP?\s*\d{1,3}\b|第\s*\d{1,3}\s*[话話集]|[-\s]\d{1,3}\b`)
	reSeparators     = regexp.MustCompile(`[-_·]`)
	reWhitespace     = regexp.MustCompile(`\s+`)
)

var mediaExtensions = map[string]struct{}{
	"mkv": {}, "mp4": {}, "avi": {}, "ts": {}, "m2ts": {}, "mts": {},
	"webm": {}, "flv": {}, "mov": {}, "wmv": {}, "rmvb": {},
	"rm": {}, "m4v": {}, "mpg": {}, "mpeg": {}, "vob": {}, "ogm": {}, "3gp": {},
}

var resolutionValues = map[int]struct{}{
	480: {}, 576: {}, 720: {}, 1080: {}, 1440: {}, 2160: {}, 4320: {},
}

func isAsciiAlphaNum(b byte) bool {
	return (b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9')
}

func hasDecimalFollower(s string, end int) bool {
	return end+1 < len(s) && s[end] == '.' && s[end+1] >= '0' && s[end+1] <= '9'
}

func isSpecialEndBoundary(s string, end int) bool {
	if end >= len(s) {
		return true
	}
	r := []rune(s[end:])[0]
	return unicode.IsSpace(r) || r == '.' || r == '-' || r == '_' || r == ']' || r == '】' || r == ')' || r == '）'
}

func isCjkRune(r rune) bool {
	return (r >= 0x4E00 && r <= 0x9FFF) || (r >= 0x3040 && r <= 0x30FF) || (r >= 0xAC00 && r <= 0xD7AF)
}

func isValidEpisode(n int, rejectResolutions bool) bool {
	return isValidEpisodeWithZero(n, rejectResolutions, false)
}

func isValidEpisodeWithZero(n int, rejectResolutions, allowZero bool) bool {
	if allowZero {
		if n < 0 {
			return false
		}
	} else if n <= 0 {
		return false
	}
	if n >= 1900 && n <= 2099 {
		return false
	}
	if rejectResolutions {
		if _, ok := resolutionValues[n]; ok {
			return false
		}
	}
	return true
}

func hasNonEpisodePrefix(text string, matchStart int) bool {
	if matchStart <= 0 {
		return false
	}
	before := text[:matchStart]
	if strings.HasSuffix(before, "第") || strings.HasSuffix(before, ".") {
		return true
	}
	return reNonEpPrefixWords.MatchString(before)
}

func stripKnownMediaExtension(name string) string {
	if lastSegmentIsMediaExtension(name) {
		return name[:strings.LastIndexByte(name, '.')]
	}
	return name
}

// ExtractSpecialInfo mirrors Kotlin EpisodeNumberExtractor.extractSpecialInfo.
func ExtractSpecialInfo(name string) *SpecialEpisodeInfo {
	stem := stripKnownMediaExtension(name)
	for _, loc := range reS00Exx.FindAllStringSubmatchIndex(stem, -1) {
		end := loc[1]
		if end < len(stem) && (isAsciiAlphaNum(stem[end]) || hasDecimalFollower(stem, end)) {
			continue
		}
		if idx, err := strconv.Atoi(stem[loc[2]:loc[3]]); err == nil && idx > 0 {
			return &SpecialEpisodeInfo{Kind: "S", Index: idx}
		}
	}
	for _, loc := range reSpecialTagNum.FindAllStringSubmatchIndex(stem, -1) {
		if !isSpecialEndBoundary(stem, loc[1]) {
			continue
		}
		kind := strings.ToUpper(stem[loc[2]:loc[3]])
		if idx, err := strconv.Atoi(stem[loc[4]:loc[5]]); err == nil && idx > 0 {
			return &SpecialEpisodeInfo{Kind: kind, Index: idx}
		}
	}
	for _, loc := range reCjkSpecialNum.FindAllStringSubmatchIndex(stem, -1) {
		end := loc[1]
		if end < len(stem) && (hasDecimalFollower(stem, end) || (stem[end] >= '0' && stem[end] <= '9')) {
			continue
		}
		if idx, err := strconv.Atoi(stem[loc[2]:loc[3]]); err == nil && idx > 0 {
			return &SpecialEpisodeInfo{Kind: "SP", Index: idx}
		}
	}
	return nil
}

// ExtractFractionalEpisode mirrors Kotlin EpisodeNumberExtractor.extractFractionalEpisode (.5 half episodes).
func ExtractFractionalEpisode(name string) *float64 {
	parseFrac := func(raw string) *float64 {
		if d, err := strconv.ParseFloat(raw, 64); err == nil && d >= 0.5 && d < 1900.0 {
			return &d
		}
		return nil
	}
	for _, loc := range reFracSxxExx.FindAllStringSubmatchIndex(name, -1) {
		if loc[1] < len(name) && isAsciiAlphaNum(name[loc[1]]) {
			continue
		}
		if d := parseFrac(name[loc[4]:loc[5]]); d != nil {
			return d
		}
	}
	if m := reFracCjkDi.FindStringSubmatch(name); len(m) >= 2 {
		if d := parseFrac(m[1]); d != nil {
			return d
		}
	}
	for _, loc := range reFracEpMarker.FindAllStringSubmatchIndex(name, -1) {
		if loc[1] < len(name) && isAsciiAlphaNum(name[loc[1]]) {
			continue
		}
		if d := parseFrac(name[loc[2]:loc[3]]); d != nil {
			return d
		}
	}
	if m := reFracBracket.FindStringSubmatch(name); len(m) >= 2 {
		if d := parseFrac(m[1]); d != nil {
			return d
		}
	}
	for _, loc := range reFracDelim.FindAllStringSubmatchIndex(name, -1) {
		end := loc[1]
		if end < len(name) {
			r := []rune(name[end:])[0]
			if isAsciiAlphaNum(name[end]) || (r >= 0x4E00 && r <= 0x9FFF) {
				continue
			}
		}
		if d := parseFrac(name[loc[2]:loc[3]]); d != nil {
			return d
		}
	}
	stem := strings.TrimSpace(stripKnownMediaExtension(name))
	if m := reFracBare.FindStringSubmatch(stem); len(m) >= 2 {
		if d := parseFrac(m[1]); d != nil {
			return d
		}
	}
	for _, loc := range reFracSpaceBracket.FindAllStringSubmatchIndex(stem, -1) {
		if hasNonEpisodePrefix(stem, loc[2]) {
			continue
		}
		if d := parseFrac(stem[loc[2]:loc[3]]); d != nil {
			return d
		}
	}
	return nil
}

// ExtractEpisode mirrors Kotlin EpisodeNumberExtractor.extractEpisode without PCRE lookahead.
func ExtractEpisode(name string) *int {
	if ExtractSpecialInfo(name) != nil {
		return nil
	}
	if ExtractFractionalEpisode(name) != nil {
		return nil
	}
	for _, loc := range reSxxExx.FindAllStringSubmatchIndex(name, -1) {
		if hasDecimalFollower(name, loc[1]) {
			continue
		}
		season, err1 := strconv.Atoi(name[loc[2]:loc[3]])
		n, err2 := strconv.Atoi(name[loc[4]:loc[5]])
		if err1 == nil && err2 == nil && season > 0 && isValidEpisodeWithZero(n, false, true) {
			return &n
		}
	}
	for _, loc := range reSeasonSpaceEp.FindAllStringSubmatchIndex(name, -1) {
		end := loc[1]
		if (end < len(name) && isAsciiAlphaNum(name[end])) || hasDecimalFollower(name, end) {
			continue
		}
		if n, err := strconv.Atoi(name[loc[4]:loc[5]]); err == nil && isValidEpisode(n, true) {
			return &n
		}
	}
	if m := reCjkDi.FindStringSubmatch(name); len(m) >= 2 {
		if n, err := strconv.Atoi(m[1]); err == nil && isValidEpisodeWithZero(n, false, true) {
			return &n
		}
	}
	for _, loc := range reEpMarker.FindAllStringSubmatchIndex(name, -1) {
		end := loc[1]
		if (end < len(name) && isAsciiAlphaNum(name[end])) || hasDecimalFollower(name, end) {
			continue
		}
		if n, err := strconv.Atoi(name[loc[2]:loc[3]]); err == nil && isValidEpisodeWithZero(n, false, true) {
			return &n
		}
	}
	for _, loc := range reBracketRangeOrSingle.FindAllStringSubmatchIndex(name, -1) {
		if n, err := strconv.Atoi(name[loc[2]:loc[3]]); err == nil && isValidEpisodeWithZero(n, true, true) {
			return &n
		}
	}
	for _, loc := range reDelimNum.FindAllStringSubmatchIndex(name, -1) {
		end := loc[1]
		if (end < len(name) && isAsciiAlphaNum(name[end])) || hasDecimalFollower(name, end) {
			continue
		}
		if n, err := strconv.Atoi(name[loc[2]:loc[3]]); err == nil && isValidEpisode(n, true) {
			return &n
		}
	}

	stem := strings.TrimSpace(stripKnownMediaExtension(name))
	if stem == "" {
		return nil
	}

	if m := reBareNumeric.FindStringSubmatch(stem); len(m) >= 2 {
		if n, err := strconv.Atoi(m[1]); err == nil && isValidEpisode(n, true) {
			return &n
		}
	}

	if gloc := reLeadingGroup.FindStringIndex(stem); gloc != nil {
		afterGroup := stem[gloc[1]:]
		if loc := reLeadingNumAfterGroup.FindStringSubmatchIndex(afterGroup); loc != nil {
			rest := afterGroup[loc[1]:]
			if len(rest) > 0 {
				firstRune := []rune(rest)[0]
				if unicode.IsSpace(firstRune) || firstRune == '-' || firstRune == '_' || isCjkRune(firstRune) {
					if n, err := strconv.Atoi(afterGroup[loc[2]:loc[3]]); err == nil && isValidEpisode(n, true) {
						return &n
					}
				}
			}
		}
	}

	if loc := reLeadingZeroPadded.FindStringSubmatchIndex(stem); loc != nil {
		rest := stem[loc[1]:]
		if len(rest) == 0 || (rest[0] != 'p' && rest[0] != 'P' && (rest[0] < '0' || rest[0] > '9')) {
			if n, err := strconv.Atoi(stem[loc[2]:loc[3]]); err == nil && isValidEpisode(n, true) {
				return &n
			}
		}
	}

	if loc := reLeadingNumSpace.FindStringSubmatchIndex(stem); loc != nil {
		rest := stem[loc[1]:]
		if len(rest) > 0 && isCjkRune([]rune(rest)[0]) {
			if n, err := strconv.Atoi(stem[loc[2]:loc[3]]); err == nil && isValidEpisode(n, true) {
				return &n
			}
		}
	}

	for _, loc := range reSpaceNumBracket.FindAllStringSubmatchIndex(stem, -1) {
		numStart := loc[2]
		if hasNonEpisodePrefix(stem, numStart) {
			continue
		}
		if n, err := strconv.Atoi(stem[loc[2]:loc[3]]); err == nil && isValidEpisode(n, true) {
			return &n
		}
	}

	if loc := reTrailingPaddedNum.FindStringSubmatchIndex(stem); loc != nil {
		numStart := loc[2]
		if !hasNonEpisodePrefix(stem, numStart) {
			if n, err := strconv.Atoi(stem[loc[2]:loc[3]]); err == nil && isValidEpisode(n, true) {
				return &n
			}
		}
	}

	return nil
}

// ExtractSeason mirrors Kotlin EpisodeNumberExtractor.extractSeason.
func ExtractSeason(name string) *int {
	for _, loc := range reSxxExx.FindAllStringSubmatchIndex(name, -1) {
		if hasDecimalFollower(name, loc[1]) {
			continue
		}
		if n, err := strconv.Atoi(name[loc[2]:loc[3]]); err == nil && n > 0 {
			return &n
		}
	}
	if m := reFracSxxExx.FindStringSubmatch(name); len(m) >= 2 {
		if n, err := strconv.Atoi(m[1]); err == nil && n > 0 {
			return &n
		}
	}
	for _, loc := range reSeasonSpaceEp.FindAllStringSubmatchIndex(name, -1) {
		end := loc[1]
		if (end < len(name) && isAsciiAlphaNum(name[end])) || hasDecimalFollower(name, end) {
			continue
		}
		s, err1 := strconv.Atoi(name[loc[2]:loc[3]])
		ep, err2 := strconv.Atoi(name[loc[4]:loc[5]])
		if err1 == nil && err2 == nil && s > 0 && isValidEpisode(ep, true) {
			return &s
		}
	}
	return nil
}

// FormatSxxExx mirrors Kotlin EpisodeNumberExtractor.formatSxxExx ("S${raw1}E${raw2}").
func FormatSxxExx(name string) *string {
	for _, loc := range reSxxExx.FindAllStringSubmatchIndex(name, -1) {
		if hasDecimalFollower(name, loc[1]) {
			continue
		}
		formatted := fmt.Sprintf("S%sE%s", name[loc[2]:loc[3]], name[loc[4]:loc[5]])
		return &formatted
	}
	return nil
}

func lastSegmentIsMediaExtension(name string) bool {
	dot := strings.LastIndexByte(name, '.')
	if dot <= 0 || dot == len(name)-1 {
		return false
	}
	ext := strings.ToLower(name[dot+1:])
	_, ok := mediaExtensions[ext]
	return ok
}

// CleanSearchKeyword mirrors Kotlin DanmakuMatcher.cleanSearchKeyword including 40-rune truncation.
func CleanSearchKeyword(fileName string) string {
	s := fileName
	if lastSegmentIsMediaExtension(fileName) {
		s = fileName[:strings.LastIndexByte(fileName, '.')]
	}
	s = reSquareTags.ReplaceAllString(s, " ")
	s = reFullSquareTags.ReplaceAllString(s, " ")
	s = reVideoTags.ReplaceAllString(s, " ")
	if loc := reCutEpMarker.FindStringIndex(s); loc != nil {
		s = s[:loc[0]]
	}
	s = reSeparators.ReplaceAllString(s, " ")
	s = reWhitespace.ReplaceAllString(s, " ")
	s = strings.TrimSpace(s)
	runes := []rune(s)
	if len(runes) > 40 {
		s = strings.TrimSpace(string(runes[:40]))
	}
	return s
}
