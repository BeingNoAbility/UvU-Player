package match

import (
	"regexp"
	"sort"
	"strconv"
	"strings"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/extract"
)

type Anime struct {
	AnimeID    int64
	AnimeTitle string
	Type       string
}

type Episode struct {
	EpisodeID     int64
	EpisodeNumber *string
	EpisodeTitle  string
}

var (
	reSeasonNamed     = regexp.MustCompile(`(?i)\bseason\s*[-_. ]*(\d{1,2})\b`)
	reSeasonOrdinal   = regexp.MustCompile(`(?i)\b(\d{1,2})(?:st|nd|rd|th)\s+season\b`)
	reSeasonDelimS    = regexp.MustCompile(`(?i)(?:^|[\s._-])s(\d{1,2})(?:$|[\s._-])`)
	reSeasonCjkDigit  = regexp.MustCompile(`第\s*(\d{1,2})\s*[季期]`)
	reSeasonCjkWord   = regexp.MustCompile(`第\s*([一二三四五六七八九十两]{1,3})\s*[季期]`)
	reSeasonWordS     = regexp.MustCompile(`(?i)\bs\s*(\d{1,2})\b`)
)

func ExtractExplicitSeason(title string) *int {
	for _, re := range []*regexp.Regexp{reSeasonNamed, reSeasonOrdinal, reSeasonDelimS, reSeasonCjkDigit} {
		if m := re.FindStringSubmatch(title); len(m) >= 2 {
			if n, err := strconv.Atoi(m[1]); err == nil && n > 0 {
				return &n
			}
		}
	}
	if m := reSeasonCjkWord.FindStringSubmatch(title); len(m) >= 2 {
		if n := parseChineseSeason(m[1]); n != nil {
			return n
		}
	}
	if m := reSeasonWordS.FindStringSubmatch(title); len(m) >= 2 {
		if n, err := strconv.Atoi(m[1]); err == nil && n > 0 {
			return &n
		}
	}
	return nil
}

func parseChineseSeason(value string) *int {
	digit := func(r rune) (int, bool) {
		switch r {
		case '一':
			return 1, true
		case '二', '两':
			return 2, true
		case '三':
			return 3, true
		case '四':
			return 4, true
		case '五':
			return 5, true
		case '六':
			return 6, true
		case '七':
			return 7, true
		case '八':
			return 8, true
		case '九':
			return 9, true
		default:
			return 0, false
		}
	}
	runes := []rune(value)
	tenIdx := -1
	for i, r := range runes {
		if r == '十' {
			tenIdx = i
			break
		}
	}
	if tenIdx >= 0 {
		tens := 1
		if tenIdx > 0 {
			d, ok := digit(runes[tenIdx-1])
			if !ok {
				return nil
			}
			tens = d
		}
		ones := 0
		if tenIdx+1 < len(runes) {
			d, ok := digit(runes[tenIdx+1])
			if !ok {
				return nil
			}
			ones = d
		}
		val := tens*10 + ones
		if val >= 1 && val <= 99 {
			return &val
		}
		return nil
	}
	if len(runes) == 1 {
		if d, ok := digit(runes[0]); ok {
			return &d
		}
	}
	return nil
}

// SelectAnimeForFileNameSearch mirrors Kotlin DanmakuMatcher.selectAnimeForFileNameSearch.
func SelectAnimeForFileNameSearch(animes []Anime, season *int) *Anime {
	return SelectAnimeForFileNameSearchWithHints(animes, season, nil, extract.FormUnknown)
}

func SelectAnimeForFileNameSearchWithHints(
	animes []Anime,
	season *int,
	arcSubtitle *string,
	mediaFormHint extract.MediaFormHint,
) *Anime {
	valid := make([]Anime, 0, len(animes))
	for _, a := range animes {
		if a.AnimeID > 0 {
			valid = append(valid, a)
		}
	}
	if len(valid) == 0 {
		return nil
	}
	if arcSubtitle != nil {
		normArc := extract.NormalizeForMatch(*arcSubtitle)
		if normArc != "" {
			var arcMatches []Anime
			for _, a := range valid {
				if strings.Contains(extract.NormalizeForMatch(a.AnimeTitle), normArc) {
					arcMatches = append(arcMatches, a)
				}
			}
			if len(arcMatches) == 1 {
				return &arcMatches[0]
			}
		}
	}
	if mediaFormHint == extract.FormMovie {
		var movieMatches []Anime
		for _, a := range valid {
			t := strings.ToLower(extract.FoldCjkVariants(a.AnimeTitle))
			if strings.EqualFold(a.Type, "movie") || strings.Contains(t, "剧场版") || strings.Contains(t, "movie") {
				movieMatches = append(movieMatches, a)
			}
		}
		if len(movieMatches) == 1 {
			return &movieMatches[0]
		}
	}
	if selected := SelectAnimeForSeason(valid, season); selected != nil {
		return selected
	}
	first := valid[0]
	return &first
}

// SelectAnimeForSeason mirrors Kotlin DanmakuMatcher.selectAnimeForSeason.
func SelectAnimeForSeason(animes []Anime, season *int) *Anime {
	valid := make([]Anime, 0, len(animes))
	for _, a := range animes {
		if a.AnimeID > 0 {
			valid = append(valid, a)
		}
	}
	if len(valid) == 1 {
		only := valid[0]
		if season == nil || *season <= 0 {
			return &only
		}
		exp := ExtractExplicitSeason(only.AnimeTitle)
		if exp != nil {
			if *exp == *season {
				return &only
			}
			return nil
		}
		if *season == 1 {
			return &only
		}
		return nil
	}
	if season == nil || *season <= 0 {
		return nil
	}
	targetSeason := *season
	var exact []Anime
	for _, a := range valid {
		if exp := ExtractExplicitSeason(a.AnimeTitle); exp != nil && *exp == targetSeason {
			exact = append(exact, a)
		}
	}
	if len(exact) == 1 {
		return &exact[0]
	}
	if len(exact) > 0 || targetSeason != 1 {
		return nil
	}
	var unmarked []Anime
	for i := range valid {
		if ExtractExplicitSeason(valid[i].AnimeTitle) == nil {
			unmarked = append(unmarked, valid[i])
		}
	}
	if len(unmarked) != 1 {
		return nil
	}
	firstSeason := unmarked[0]
	for _, cand := range valid {
		if cand.AnimeID == firstSeason.AnimeID && cand.AnimeTitle == firstSeason.AnimeTitle {
			continue
		}
		if exp := ExtractExplicitSeason(cand.AnimeTitle); exp != nil && *exp <= 1 {
			return nil
		}
	}
	return &firstSeason
}

func episodeNumValue(ep Episode) (int, bool) {
	if ep.EpisodeNumber == nil {
		return 0, false
	}
	n, err := strconv.Atoi(strings.TrimSpace(*ep.EpisodeNumber))
	if err != nil {
		return 0, false
	}
	return n, true
}

func findByNumber(episodes []Episode, num int) *Episode {
	for i := range episodes {
		if n, ok := episodeNumValue(episodes[i]); ok && n == num {
			return &episodes[i]
		}
	}
	return nil
}

func locateEpisodeByOrdinal(episodes []Episode, ordinal int) *Episode {
	if ordinal <= 0 {
		return nil
	}
	type pair struct {
		num int
		ep  Episode
	}
	var numbered []pair
	for _, ep := range episodes {
		if n, ok := episodeNumValue(ep); ok && n > 0 {
			numbered = append(numbered, pair{num: n, ep: ep})
		}
	}
	sort.Slice(numbered, func(i, j int) bool {
		return numbered[i].num < numbered[j].num
	})
	for i := 1; i < len(numbered); i++ {
		if numbered[i].num != numbered[i-1].num+1 {
			return nil
		}
	}
	if ordinal-1 >= 0 && ordinal-1 < len(numbered) {
		found := numbered[ordinal-1].ep
		return &found
	}
	return nil
}

// LocateEpisode mirrors Kotlin DanmakuMatcher.locateEpisode.
func LocateEpisode(
	episodes []Episode,
	fileName string,
	episodeHint *int,
	episodeOrdinalHint *int,
	bangumiEpisodeOffset int64,
	allowReverseOffset bool,
	allowFileNameFallback bool,
) *Episode {
	return LocateEpisodeWithSibling(episodes, fileName, episodeHint, episodeOrdinalHint, bangumiEpisodeOffset, allowReverseOffset, allowFileNameFallback, nil)
}

func LocateEpisodeWithSibling(
	episodes []Episode,
	fileName string,
	episodeHint *int,
	episodeOrdinalHint *int,
	bangumiEpisodeOffset int64,
	allowReverseOffset bool,
	allowFileNameFallback bool,
	siblingMinEpisode *int,
) *Episode {
	if episodeHint != nil {
		if ep := findByNumber(episodes, *episodeHint); ep != nil {
			return ep
		}
	}
	offset := int(bangumiEpisodeOffset)
	if int64(offset) == bangumiEpisodeOffset && offset != 0 && episodeHint != nil {
		seriesNumber := *episodeHint - offset
		if seriesNumber > 0 {
			if ep := findByNumber(episodes, seriesNumber); ep != nil {
				return ep
			}
		}
	}
	if episodeOrdinalHint != nil {
		if ep := locateEpisodeByOrdinal(episodes, *episodeOrdinalHint); ep != nil {
			return ep
		}
	}
	if int64(offset) == bangumiEpisodeOffset && offset != 0 && episodeHint != nil && allowReverseOffset {
		withinNumber := *episodeHint + offset
		if withinNumber > 0 {
			if ep := findByNumber(episodes, withinNumber); ep != nil {
				return ep
			}
		}
	}
	if episodeHint != nil && siblingMinEpisode != nil && *siblingMinEpisode > 1 {
		rel := *episodeHint - *siblingMinEpisode + 1
		if rel > 0 {
			if ep := findByNumber(episodes, rel); ep != nil {
				return ep
			}
		}
	}
	if !allowFileNameFallback {
		return nil
	}
	epNum := extract.ExtractEpisode(fileName)
	if epNum != nil {
		if ep := findByNumber(episodes, *epNum); ep != nil {
			return ep
		}
		if siblingMinEpisode != nil && *siblingMinEpisode > 1 {
			rel := *epNum - *siblingMinEpisode + 1
			if rel > 0 {
				if ep := findByNumber(episodes, rel); ep != nil {
					return ep
				}
			}
		}
		return nil
	}
	if episodeHint == nil {
		if len(episodes) == 1 {
			ep := episodes[0]
			return &ep
		}
		var numbered []Episode
		for _, ep := range episodes {
			if n, ok := episodeNumValue(ep); ok && n > 0 {
				numbered = append(numbered, ep)
			}
		}
		if len(numbered) == 1 {
			ep := numbered[0]
			return &ep
		}
	}
	return nil
}
