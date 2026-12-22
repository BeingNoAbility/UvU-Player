package match

import (
	"fmt"
	"math"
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

type DandanMatchCandidate struct {
	EpisodeID    int64
	AnimeID      int64
	AnimeTitle   string
	EpisodeTitle string
	Type         string
	Shift        int
}

type AnimeSearchSelection struct {
	Anime     Anime
	Ambiguous bool
}

var (
	reSeasonNamed     = regexp.MustCompile(`(?i)\bseason\s*[-_. ]*(\d{1,2})\b`)
	reSeasonOrdinal   = regexp.MustCompile(`(?i)\b(\d{1,2})(?:st|nd|rd|th)\s+season\b`)
	reSeasonDelimS    = regexp.MustCompile(`(?i)(?:^|[\s._-])s(\d{1,2})(?:$|[\s._-])`)
	reSeasonCjkDigit  = regexp.MustCompile(`第\s*(\d{1,2})\s*[季期]`)
	reSeasonBareQi    = regexp.MustCompile(`(?:^|[\s\p{Han}\p{Hiragana}\p{Katakana}._-])(\d{1,2})\s*期`)
	reSeasonCjkWord   = regexp.MustCompile(`第\s*([一二三四五六七八九十两]{1,3})\s*[季期]`)
	reSeasonWordS     = regexp.MustCompile(`(?i)\bs\s*(\d{1,2})\b`)
	reSeasonRoman     = regexp.MustCompile(`(?:^|[\s._\-:：/])(II|III|IV)(?:$|[\s._\-:：/\[【(（])`)
	rePartBeforeRoman = regexp.MustCompile(`(?i)(?:part|cour)[\s._\-:：/]*$`)
)

func ExtractExplicitSeason(title string) *int {
	for _, re := range []*regexp.Regexp{reSeasonNamed, reSeasonOrdinal, reSeasonDelimS, reSeasonCjkDigit, reSeasonBareQi} {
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
	for _, r := range title {
		switch r {
		case '\u2161':
			v := 2
			return &v
		case '\u2162':
			v := 3
			return &v
		case '\u2163':
			v := 4
			return &v
		}
	}
	if loc := reSeasonRoman.FindStringSubmatchIndex(title); loc != nil {
		before := title[:loc[0]]
		if !rePartBeforeRoman.MatchString(before) {
			switch title[loc[2]:loc[3]] {
			case "II":
				v := 2
				return &v
			case "III":
				v := 3
				return &v
			case "IV":
				v := 4
				return &v
			}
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

func isMovieAnimeTitle(title, typ string) bool {
	t := strings.ToLower(extract.FoldCjkVariants(title))
	return strings.EqualFold(typ, "movie") || strings.Contains(t, "剧场版") || strings.Contains(t, "movie")
}

func scoreDandanAnime(
	title, typ, normQuery string,
	seasonHint, partHint *int,
	normArc string,
	mediaFormHint extract.MediaFormHint,
) int {
	score := 0
	normTitle := extract.NormalizeForMatch(title)
	if normQuery != "" && normTitle != "" {
		switch {
		case normTitle == normQuery:
			score += 100
		case strings.Contains(normTitle, normQuery):
			score += 55
		case len([]rune(normTitle)) >= 2 && strings.Contains(normQuery, normTitle):
			score += 35
		default:
			setA := make(map[rune]struct{})
			for _, r := range normQuery {
				setA[r] = struct{}{}
			}
			setB := make(map[rune]struct{})
			for _, r := range normTitle {
				setB[r] = struct{}{}
			}
			common := 0
			for r := range setA {
				if _, ok := setB[r]; ok {
					common++
				}
			}
			denom := len(setA)
			if len(setB) < denom {
				denom = len(setB)
			}
			if denom < 1 {
				denom = 1
			}
			score += int(math.Round((float64(common) / float64(denom)) * 35.0))
		}
	}
	if normArc != "" && strings.Contains(normTitle, normArc) {
		score += 65
	}
	candSeason := ExtractExplicitSeason(title)
	if seasonHint != nil {
		if candSeason != nil && *candSeason == *seasonHint {
			score += 80
		} else if *seasonHint == 1 && candSeason == nil {
			score += 30
		} else if candSeason != nil && *candSeason != *seasonHint {
			score -= 45
		}
	} else if candSeason == nil {
		score += 15
	}
	if partHint != nil {
		candPart := extract.ExtractPartHint(title)
		if candPart != nil && *candPart == *partHint {
			score += 45
		} else if candPart != nil && *candPart != *partHint {
			score -= 30
		}
	}
	isMovie := isMovieAnimeTitle(title, typ)
	isTv := strings.EqualFold(typ, "tvseries") || strings.EqualFold(typ, "web")
	if mediaFormHint == extract.FormMovie {
		if isMovie {
			score += 50
		} else if isTv {
			score -= 25
		}
	} else {
		if isTv {
			score += 20
		}
		if isMovie {
			score -= 30
		}
	}
	return score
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
	sel := SelectAnimeForFileNameSearchDetailed(animes, season, arcSubtitle, mediaFormHint, "", nil)
	if sel == nil {
		return nil
	}
	a := sel.Anime
	return &a
}

func SelectAnimeForFileNameSearchDetailed(
	animes []Anime,
	season *int,
	arcSubtitle *string,
	mediaFormHint extract.MediaFormHint,
	queryTitle string,
	partHint *int,
) *AnimeSearchSelection {
	valid := make([]Anime, 0, len(animes))
	for _, a := range animes {
		if a.AnimeID > 0 {
			valid = append(valid, a)
		}
	}
	if len(valid) == 0 {
		return nil
	}
	if len(valid) == 1 {
		return &AnimeSearchSelection{Anime: valid[0], Ambiguous: false}
	}
	normArc := ""
	if arcSubtitle != nil {
		normArc = extract.NormalizeForMatch(*arcSubtitle)
		if normArc != "" {
			var arcMatches []Anime
			for _, a := range valid {
				if strings.Contains(extract.NormalizeForMatch(a.AnimeTitle), normArc) {
					arcMatches = append(arcMatches, a)
				}
			}
			if len(arcMatches) == 1 {
				return &AnimeSearchSelection{Anime: arcMatches[0], Ambiguous: false}
			}
		}
	}
	if mediaFormHint == extract.FormMovie {
		var movieMatches []Anime
		for _, a := range valid {
			if isMovieAnimeTitle(a.AnimeTitle, a.Type) {
				movieMatches = append(movieMatches, a)
			}
		}
		if len(movieMatches) == 1 {
			return &AnimeSearchSelection{Anime: movieMatches[0], Ambiguous: false}
		}
	}
	if selected := SelectAnimeForSeason(valid, season); selected != nil {
		return &AnimeSearchSelection{Anime: *selected, Ambiguous: false}
	}

	normQuery := extract.NormalizeForMatch(queryTitle)
	type scoredAnime struct {
		anime Anime
		score int
	}
	scored := make([]scoredAnime, len(valid))
	for i, cand := range valid {
		scored[i] = scoredAnime{
			anime: cand,
			score: scoreDandanAnime(cand.AnimeTitle, cand.Type, normQuery, season, partHint, normArc, mediaFormHint),
		}
	}
	sort.SliceStable(scored, func(i, j int) bool {
		return scored[i].score > scored[j].score
	})
	ambiguous := (scored[0].score - scored[1].score) < 25
	return &AnimeSearchSelection{Anime: scored[0].anime, Ambiguous: ambiguous}
}

// DisambiguateDandanMatches mirrors Kotlin DanmakuMatcher.disambiguateDandanMatches.
func DisambiguateDandanMatches(
	matches []DandanMatchCandidate,
	fileName string,
	signals *extract.MediaIdentitySignals,
	seasonHint, episodeHint *int,
) *DandanMatchCandidate {
	var valid []DandanMatchCandidate
	for _, m := range matches {
		if m.EpisodeID > 0 && m.AnimeID > 0 {
			valid = append(valid, m)
		}
	}
	if len(valid) == 0 {
		return nil
	}
	refTitle := ""
	if signals != nil && strings.TrimSpace(signals.SeriesRoot) != "" {
		refTitle = signals.SeriesRoot
	} else if signals != nil && len(signals.QueryCandidates) > 0 && strings.TrimSpace(signals.QueryCandidates[0]) != "" {
		refTitle = signals.QueryCandidates[0]
	} else {
		refTitle = extract.CleanSearchKeyword(fileName)
	}
	normRef := extract.NormalizeForMatch(refTitle)
	if normRef == "" {
		return nil
	}
	effSeason := seasonHint
	if effSeason == nil && signals != nil {
		effSeason = signals.SeasonHint
	}
	if effSeason == nil {
		effSeason = extract.ExtractSeason(fileName)
	}
	effEp := episodeHint
	if effEp == nil && signals != nil {
		effEp = signals.EpisodeHint
	}
	normArc := ""
	mediaForm := extract.FormUnknown
	var partHint *int
	var isSpecial bool
	var specialIdx *int
	var epDec *float64
	if signals != nil {
		if signals.ArcSubtitle != nil {
			normArc = extract.NormalizeForMatch(*signals.ArcSubtitle)
		}
		mediaForm = signals.MediaFormHint
		partHint = signals.PartHint
		isSpecial = signals.IsSpecial
		specialIdx = signals.SpecialIndex
		epDec = signals.EpisodeDecimalHint
	}

	type scoredMatch struct {
		cand  DandanMatchCandidate
		score int
	}
	scored := make([]scoredMatch, len(valid))
	for i, cand := range valid {
		s := scoreDandanAnime(cand.AnimeTitle, cand.Type, normRef, effSeason, partHint, normArc, mediaForm)
		switch {
		case isSpecial && specialIdx != nil:
			if sp := extract.ExtractSpecialInfo(cand.EpisodeTitle); sp != nil && sp.Index == *specialIdx {
				s += 55
			} else {
				s -= 40
			}
		case epDec != nil:
			if cd := extract.ExtractFractionalEpisode(cand.EpisodeTitle); cd != nil && math.Abs(*cd-*epDec) < 1e-6 {
				s += 55
			} else {
				s -= 40
			}
		case effEp != nil:
			if ce := extract.ExtractEpisode(cand.EpisodeTitle); ce != nil && *ce == *effEp {
				s += 55
			} else if ce != nil && *ce != *effEp {
				s -= 45
			}
		}
		scored[i] = scoredMatch{cand: cand, score: s}
	}
	sort.SliceStable(scored, func(i, j int) bool {
		return scored[i].score > scored[j].score
	})
	if scored[0].score < 100 {
		return nil
	}
	if len(scored) >= 2 && (scored[0].score-scored[1].score) < 40 {
		return nil
	}
	res := scored[0].cand
	return &res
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

func findSpecialEpisode(episodes []Episode, idx int) *Episode {
	pat := regexp.MustCompile(fmt.Sprintf(`(?i)^(?:S|SP|OVA|OAD)0*%d$`, idx))
	for i := range episodes {
		if episodes[i].EpisodeNumber == nil {
			continue
		}
		raw := strings.TrimSpace(*episodes[i].EpisodeNumber)
		if raw != "" && pat.MatchString(raw) {
			return &episodes[i]
		}
	}
	return nil
}

func findDecimalEpisode(episodes []Episode, target float64) *Episode {
	for i := range episodes {
		if episodes[i].EpisodeNumber == nil {
			continue
		}
		if v, err := strconv.ParseFloat(strings.TrimSpace(*episodes[i].EpisodeNumber), 64); err == nil && math.Abs(v-target) < 1e-6 {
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
	return LocateEpisodeWithHints(episodes, fileName, episodeHint, episodeOrdinalHint, bangumiEpisodeOffset, allowReverseOffset, allowFileNameFallback, nil, false, nil, nil)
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
	return LocateEpisodeWithHints(episodes, fileName, episodeHint, episodeOrdinalHint, bangumiEpisodeOffset, allowReverseOffset, allowFileNameFallback, siblingMinEpisode, false, nil, nil)
}

func LocateEpisodeWithHints(
	episodes []Episode,
	fileName string,
	episodeHint *int,
	episodeOrdinalHint *int,
	bangumiEpisodeOffset int64,
	allowReverseOffset bool,
	allowFileNameFallback bool,
	siblingMinEpisode *int,
	isSpecial bool,
	specialIndex *int,
	episodeDecimalHint *float64,
) *Episode {
	return locateEpisodeCore(
		episodes,
		fileName,
		episodeHint,
		episodeOrdinalHint,
		bangumiEpisodeOffset,
		allowReverseOffset,
		allowFileNameFallback,
		siblingMinEpisode,
		isSpecial,
		specialIndex,
		episodeDecimalHint,
		false,
	)
}

// LocateEpisodeForFolderBinding enforces strictOffset when bangumiEpisodeOffset != 0 so out-of-range
// episodes never silently snap back to an unshifted episodeHint or filename fallback.
func LocateEpisodeForFolderBinding(
	episodes []Episode,
	fileName string,
	episodeHint *int,
	bangumiEpisodeOffset int64,
	siblingMinEpisode *int,
	isSpecial bool,
	specialIndex *int,
	episodeDecimalHint *float64,
) *Episode {
	return locateEpisodeCore(
		episodes,
		fileName,
		episodeHint,
		nil,
		bangumiEpisodeOffset,
		false,
		bangumiEpisodeOffset == 0,
		siblingMinEpisode,
		isSpecial,
		specialIndex,
		episodeDecimalHint,
		bangumiEpisodeOffset != 0,
	)
}

func locateEpisodeCore(
	episodes []Episode,
	fileName string,
	episodeHint *int,
	episodeOrdinalHint *int,
	bangumiEpisodeOffset int64,
	allowReverseOffset bool,
	allowFileNameFallback bool,
	siblingMinEpisode *int,
	isSpecial bool,
	specialIndex *int,
	episodeDecimalHint *float64,
	strictOffset bool,
) *Episode {
	var fileSpecial *extract.SpecialEpisodeInfo
	if !isSpecial {
		fileSpecial = extract.ExtractSpecialInfo(fileName)
	}
	effSpecial := isSpecial || (episodeHint == nil && episodeDecimalHint == nil && fileSpecial != nil)
	effSpecialIdx := specialIndex
	if effSpecialIdx == nil && fileSpecial != nil {
		idx := fileSpecial.Index
		effSpecialIdx = &idx
	}
	if effSpecial {
		if effSpecialIdx == nil || *effSpecialIdx <= 0 {
			return nil
		}
		return findSpecialEpisode(episodes, *effSpecialIdx)
	}

	effDecimal := episodeDecimalHint
	if effDecimal == nil && episodeHint == nil {
		effDecimal = extract.ExtractFractionalEpisode(fileName)
	}
	if effDecimal != nil {
		return findDecimalEpisode(episodes, *effDecimal)
	}

	if episodeHint != nil && *episodeHint == 0 {
		return findByNumber(episodes, 0)
	}

	offset := int(bangumiEpisodeOffset)
	if int64(offset) == bangumiEpisodeOffset && offset != 0 {
		if episodeHint != nil {
			seriesNumber := *episodeHint - offset
			if seriesNumber > 0 {
				if ep := findByNumber(episodes, seriesNumber); ep != nil {
					return ep
				}
			}
		}
		if strictOffset {
			return nil
		}
	}
	if episodeHint != nil {
		if ep := findByNumber(episodes, *episodeHint); ep != nil {
			return ep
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
		if *epNum == 0 {
			return findByNumber(episodes, 0)
		}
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
