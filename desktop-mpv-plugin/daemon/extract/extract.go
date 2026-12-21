package extract

import (
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"unicode"
)

var (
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
	reNonEpPrefixWords     = regexp.MustCompile(`(?i)(?:part|vol\.?|season|movie|film|no\.?|ver\.?|disc|cd|h\.?|x)\s*$`)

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

func isCjkRune(r rune) bool {
	return (r >= 0x4E00 && r <= 0x9FFF) || (r >= 0x3040 && r <= 0x30FF) || (r >= 0xAC00 && r <= 0xD7AF)
}

func isValidEpisode(n int, rejectResolutions bool) bool {
	if n <= 0 {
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

// ExtractEpisode mirrors Kotlin EpisodeNumberExtractor.extractEpisode without PCRE lookahead.
func ExtractEpisode(name string) *int {
	if m := reSxxExx.FindStringSubmatch(name); len(m) >= 3 {
		if n, err := strconv.Atoi(m[2]); err == nil && isValidEpisode(n, false) {
			return &n
		}
	}
	for _, loc := range reSeasonSpaceEp.FindAllStringSubmatchIndex(name, -1) {
		end := loc[1]
		if end < len(name) && isAsciiAlphaNum(name[end]) {
			continue
		}
		if n, err := strconv.Atoi(name[loc[4]:loc[5]]); err == nil && isValidEpisode(n, true) {
			return &n
		}
	}
	if m := reCjkDi.FindStringSubmatch(name); len(m) >= 2 {
		if n, err := strconv.Atoi(m[1]); err == nil && isValidEpisode(n, false) {
			return &n
		}
	}
	for _, loc := range reEpMarker.FindAllStringSubmatchIndex(name, -1) {
		end := loc[1]
		if end < len(name) && isAsciiAlphaNum(name[end]) {
			continue
		}
		if n, err := strconv.Atoi(name[loc[2]:loc[3]]); err == nil && isValidEpisode(n, false) {
			return &n
		}
	}
	for _, loc := range reBracketRangeOrSingle.FindAllStringSubmatchIndex(name, -1) {
		if n, err := strconv.Atoi(name[loc[2]:loc[3]]); err == nil && isValidEpisode(n, true) {
			return &n
		}
	}
	for _, loc := range reDelimNum.FindAllStringSubmatchIndex(name, -1) {
		end := loc[1]
		if end < len(name) && isAsciiAlphaNum(name[end]) {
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
	if m := reSxxExx.FindStringSubmatch(name); len(m) >= 2 {
		if n, err := strconv.Atoi(m[1]); err == nil && n > 0 {
			return &n
		}
	}
	for _, loc := range reSeasonSpaceEp.FindAllStringSubmatchIndex(name, -1) {
		end := loc[1]
		if end < len(name) && isAsciiAlphaNum(name[end]) {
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
	if m := reSxxExx.FindStringSubmatch(name); len(m) >= 3 {
		formatted := fmt.Sprintf("S%sE%s", m[1], m[2])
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
