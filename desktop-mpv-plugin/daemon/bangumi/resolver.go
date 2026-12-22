package bangumi

import (
	"context"
	"errors"
	"math"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/extract"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/match"
)

type AttributionSource string

const (
	AttribManualOverride AttributionSource = "MANUAL_OVERRIDE"
	AttribLocalCache     AttributionSource = "LOCAL_CACHE"
	AttribDandanBridge   AttributionSource = "DANDAN_BRIDGE"
	AttribFilenameSearch AttributionSource = "FILENAME_SEARCH"
	AttribNone           AttributionSource = "NONE"
)

const (
	maxHTTPBudget   = 8
	maxSearchQuery  = 3
	maxSequelHops   = 4
	earlyStopScore  = 130
	earlyStopMargin = 40
)

var reBangumiSubjectURL = regexp.MustCompile(`(?i)(?:bgm\.tv|bangumi\.tv|chii\.in)/subject/(\d+)`)

func ExtractBangumiSubjectIDFromURL(raw string) *int64 {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return nil
	}
	if m := reBangumiSubjectURL.FindStringSubmatch(trimmed); len(m) >= 2 {
		if id, err := strconv.ParseInt(m[1], 10, 64); err == nil && id > 0 {
			return &id
		}
	}
	return nil
}

type AttributionRequest struct {
	CacheKey         string
	FileName         string
	DandanAnimeTitle string
	DandanAnimeID    int64
	DandanBangumiURL string
	EpisodeHint      *int
	SeasonHint       *int
	ManualSubjectID  *int64
	Signals          *extract.MediaIdentitySignals
	FolderCacheKey   string
}

type AttributionResult struct {
	SubjectID    *int64
	SubjectTitle string
	EpisodeID    *int64
	EpisodeTitle string
	EpisodeSort  *int
	Conflict     bool
	Candidates   []Candidate
	Source       AttributionSource
}

type StandaloneResolver struct {
	catalog  Catalog
	comments CommentProvider
	cache    *LocalCache
}

func NewStandaloneResolver(catalog Catalog, comments CommentProvider, cache *LocalCache) *StandaloneResolver {
	return &StandaloneResolver{catalog: catalog, comments: comments, cache: cache}
}

type httpBudget struct {
	used        int
	maxCalls    int
	rateLimited bool
}

func (b *httpBudget) canSpend() bool {
	return !b.rateLimited && b.used < b.maxCalls
}

func (b *httpBudget) spend() bool {
	if !b.canSpend() {
		return false
	}
	b.used++
	return true
}

func (b *httpBudget) markErr(err error) {
	if errors.Is(err, ErrRateLimited) {
		b.rateLimited = true
	}
}

func (r *StandaloneResolver) supportsRelated() bool {
	if ext, ok := r.catalog.(ExtendedCatalog); ok {
		return ext.SupportsRelatedSubjects()
	}
	return false
}

func (r *StandaloneResolver) searchCatalog(ctx context.Context, keyword string, limit int, types []int) ([]Candidate, error) {
	if ext, ok := r.catalog.(ExtendedCatalog); ok {
		return ext.SearchWithTypes(ctx, keyword, limit, types)
	}
	return r.catalog.Search(ctx, keyword, limit)
}

func (r *StandaloneResolver) relatedSubjects(ctx context.Context, subjectID int64) ([]RelatedSubject, error) {
	if ext, ok := r.catalog.(ExtendedCatalog); ok {
		return ext.GetRelatedSubjects(ctx, subjectID)
	}
	return nil, nil
}

func canWriteFolderCache(folderKey string, signals *extract.MediaIdentitySignals, mediaForm extract.MediaFormHint, manual bool) bool {
	if strings.TrimSpace(folderKey) == "" || signals == nil {
		return false
	}
	if signals.IsGenericFolder || signals.IsHeterogeneousFolder {
		return false
	}
	if manual {
		return !signals.IsSpecial
	}
	if signals.IsSpecial {
		return false
	}
	if mediaForm == extract.FormMovie || signals.MediaFormHint == extract.FormMovie {
		return false
	}
	return signals.RegularSiblingCount >= 2 && signals.EpisodeHint != nil
}

func computeAutoCacheTTL(airDate *string, conflict bool) time.Duration {
	if conflict {
		return ShortAutoCacheTTL
	}
	if airDate == nil || len(strings.TrimSpace(*airDate)) < 10 {
		return DefaultAutoCacheTTL
	}
	parsed, err := time.Parse("2006-01-02", strings.TrimSpace(*airDate)[:10])
	if err != nil {
		return DefaultAutoCacheTTL
	}
	if time.Since(parsed) < 180*24*time.Hour {
		return ShortAutoCacheTTL
	}
	return DefaultAutoCacheTTL
}

// CanWriteFolderDanmakuBinding enforces strict anti-poisoning rules for folder-level danmaku propagation.
func CanWriteFolderDanmakuBinding(folderKey string, signals *extract.MediaIdentitySignals, pickedNum, localNum int) bool {
	if strings.TrimSpace(folderKey) == "" || signals == nil {
		return false
	}
	if signals.IsGenericFolder || signals.IsHeterogeneousFolder || signals.IsSpecial {
		return false
	}
	if signals.MediaFormHint == extract.FormMovie || signals.MediaFormHint == extract.FormOVA || signals.MediaFormHint == extract.FormSP {
		return false
	}
	return pickedNum > 0 && localNum > 0
}

// ShouldUseFolderDanmakuBinding checks whether a cached folder danmaku binding is safe to apply to signals.
func ShouldUseFolderDanmakuBinding(binding FolderDanmakuBinding, signals *extract.MediaIdentitySignals) bool {
	if signals == nil || signals.IsGenericFolder || signals.IsHeterogeneousFolder || signals.IsSpecial {
		return false
	}
	curForm := signals.MediaFormHint
	if curForm == extract.FormMovie || curForm == extract.FormOVA || curForm == extract.FormSP {
		return false
	}
	cachedForm := extract.MediaFormHint(binding.MediaForm)
	if (cachedForm == extract.FormMovie || cachedForm == extract.FormOVA || cachedForm == extract.FormSP) && curForm == extract.FormTV {
		return false
	}
	fileOnly := extract.ParseMediaIdentitySignals(signals.FileName, "", nil)
	fileTitle := strings.TrimSpace(fileOnly.SeriesRoot)
	if fileTitle != "" {
		overlapCached := hasTitleOverlap(fileTitle, binding.AnimeTitle)
		overlapRoot := hasTitleOverlap(fileTitle, signals.SeriesRoot)
		overlapSample := strings.TrimSpace(binding.SampleFileTitle) != "" && hasTitleOverlap(fileTitle, binding.SampleFileTitle)
		if !overlapCached && !overlapRoot && !overlapSample {
			fileIsPureLatin := isPureLatinTitle(fileTitle)
			sameScriptConflict := true
			if fileIsPureLatin {
				sameScriptConflict = (strings.TrimSpace(binding.SampleFileTitle) != "" && isPureLatinTitle(binding.SampleFileTitle)) ||
					(strings.TrimSpace(binding.AnimeTitle) != "" && isPureLatinTitle(binding.AnimeTitle)) ||
					(strings.TrimSpace(signals.SeriesRoot) != "" && isPureLatinTitle(signals.SeriesRoot))
			}
			if sameScriptConflict {
				return false
			}
		}
	}
	return true
}

func shouldUseFolderEntry(entry FolderConsensusEntry, signals *extract.MediaIdentitySignals) bool {
	if signals == nil || signals.IsGenericFolder || signals.IsHeterogeneousFolder {
		return false
	}
	cachedForm := extract.MediaFormHint(entry.MediaForm)
	curForm := signals.MediaFormHint
	if cachedForm == extract.FormTV && (curForm == extract.FormMovie || curForm == extract.FormOVA || curForm == extract.FormSP) {
		return false
	}
	if (cachedForm == extract.FormMovie || cachedForm == extract.FormOVA || cachedForm == extract.FormSP) && curForm == extract.FormTV {
		return false
	}
	if cachedForm == extract.FormMovie && signals.EpisodeHint != nil && signals.RegularSiblingCount >= 3 {
		return false
	}
	fileOnly := extract.ParseMediaIdentitySignals(signals.FileName, "", nil)
	fileTitle := strings.TrimSpace(fileOnly.SeriesRoot)
	if fileTitle != "" {
		overlapCached := hasTitleOverlap(fileTitle, entry.Title)
		overlapRoot := hasTitleOverlap(fileTitle, signals.SeriesRoot)
		overlapSample := strings.TrimSpace(entry.SampleFileTitle) != "" && hasTitleOverlap(fileTitle, entry.SampleFileTitle)
		if !overlapCached && !overlapRoot && !overlapSample {
			fileIsPureLatin := isPureLatinTitle(fileTitle)
			sameScriptConflict := true
			if fileIsPureLatin {
				sameScriptConflict = (strings.TrimSpace(entry.SampleFileTitle) != "" && isPureLatinTitle(entry.SampleFileTitle)) ||
					(strings.TrimSpace(entry.Title) != "" && isPureLatinTitle(entry.Title)) ||
					(strings.TrimSpace(signals.SeriesRoot) != "" && isPureLatinTitle(signals.SeriesRoot))
			}
			if sameScriptConflict {
				return false
			}
		}
	}
	return true
}

func extractSampleFileTitle(signals *extract.MediaIdentitySignals) string {
	if signals == nil || strings.TrimSpace(signals.FileName) == "" {
		return ""
	}
	return extract.ParseMediaIdentitySignals(signals.FileName, "", nil).SeriesRoot
}

func isPureLatinTitle(raw string) bool {
	return isPureASCIILatinOrDigit(normalizeTitle(raw))
}

func containsInt(slice []int, target int) bool {
	for _, v := range slice {
		if v == target {
			return true
		}
	}
	return false
}

func isMoviePlatform(platform string) bool {
	return platform == "剧场版" || platform == "电影"
}

func isTVSeriesPlatform(platform string) bool {
	switch platform {
	case "TV", "WEB", "日剧", "美剧", "华语剧", "欧美剧", "韩剧", "英剧", "港剧", "台剧", "电视剧", "网剧":
		return true
	default:
		return false
	}
}

func inferMediaForm(subj *Candidate, signals *extract.MediaIdentitySignals) extract.MediaFormHint {
	if subj != nil && subj.Platform != nil {
		p := strings.TrimSpace(*subj.Platform)
		switch {
		case isMoviePlatform(p):
			return extract.FormMovie
		case p == "OVA":
			return extract.FormOVA
		case isTVSeriesPlatform(p):
			return extract.FormTV
		}
	}
	if signals != nil && signals.MediaFormHint != extract.FormUnknown {
		return signals.MediaFormHint
	}
	return extract.FormUnknown
}

func subjectTypeValue(cand *Candidate) int {
	if cand == nil || cand.Type == nil || *cand.Type <= 0 {
		return 0
	}
	return *cand.Type
}

func (r *StandaloneResolver) isAutoCacheTypeCompatible(
	ctx context.Context,
	cachedSubjectType int,
	subjectID int64,
	allowedTypes []int,
	budget *httpBudget,
	onBackfill func(int),
	onEvict func(),
) bool {
	if cachedSubjectType > 0 {
		if containsInt(allowedTypes, cachedSubjectType) {
			return true
		}
		if onEvict != nil {
			onEvict()
		}
		return false
	}
	if containsInt(allowedTypes, 2) {
		return true
	}
	if r.catalog == nil || !budget.spend() {
		return false
	}
	subj, err := r.catalog.GetSubject(ctx, subjectID)
	budget.markErr(err)
	if err != nil {
		return false
	}
	if subj != nil && subj.Type != nil && containsInt(allowedTypes, *subj.Type) {
		if onBackfill != nil {
			onBackfill(*subj.Type)
		}
		return true
	}
	if onEvict != nil {
		onEvict()
	}
	return false
}

func (r *StandaloneResolver) Resolve(ctx context.Context, req AttributionRequest) AttributionResult {
	budget := &httpBudget{maxCalls: maxHTTPBudget}
	signals := req.Signals
	var siblingMinEp *int
	if signals != nil {
		siblingMinEp = signals.SiblingMinEpisode
	}
	isSpecial := false
	var specialIndex *int
	if signals != nil {
		isSpecial = signals.IsSpecial
		specialIndex = signals.SpecialIndex
	} else if sp := extract.ExtractSpecialInfo(req.FileName); sp != nil {
		isSpecial = true
		idx := sp.Index
		specialIndex = &idx
	}
	var epDecimal *float64
	if !isSpecial {
		if signals != nil && signals.EpisodeDecimalHint != nil {
			epDecimal = signals.EpisodeDecimalHint
		} else {
			epDecimal = extract.ExtractFractionalEpisode(req.FileName)
		}
	}
	var epQuery *int
	if !isSpecial && epDecimal == nil {
		epQuery = req.EpisodeHint
		if epQuery == nil && signals != nil {
			epQuery = signals.EpisodeHint
		}
		if epQuery == nil {
			epQuery = extract.ExtractEpisode(req.FileName)
		}
	}
	allowZero := epQuery != nil && *epQuery == 0
	var epHint *int
	if epQuery != nil && *epQuery > 0 {
		epHint = epQuery
	}
	epOpts := episodeResolveOpts{
		allowZero:          allowZero,
		isSpecial:          isSpecial,
		specialIndex:       specialIndex,
		episodeDecimalHint: epDecimal,
	}
	seasonHint := req.SeasonHint
	if seasonHint == nil && signals != nil {
		seasonHint = signals.SeasonHint
	}
	if seasonHint == nil && strings.TrimSpace(req.DandanAnimeTitle) != "" {
		seasonHint = match.ExtractExplicitSeason(req.DandanAnimeTitle)
	}
	if seasonHint == nil {
		seasonHint = extract.ExtractSeason(req.FileName)
	}

	// 1. Manual override
	if req.ManualSubjectID != nil && *req.ManualSubjectID > 0 {
		sid := *req.ManualSubjectID
		var subj *Candidate
		var chosenTitle string
		if r.catalog != nil && budget.spend() {
			s, err := r.catalog.GetSubject(ctx, sid)
			budget.markErr(err)
			if err == nil && s != nil {
				subj = s
				chosenTitle = s.Title
			}
		}
		if r.cache != nil {
			st := subjectTypeValue(subj)
			r.cache.SaveAttributionWithType(req.CacheKey, sid, chosenTitle, st, true)
			form := inferMediaForm(subj, signals)
			if canWriteFolderCache(req.FolderCacheKey, signals, form, true) {
				r.cache.SaveFolderConsensus(req.FolderCacheKey, FolderConsensusEntry{
					SubjectID:       sid,
					Title:           chosenTitle,
					MediaForm:       string(form),
					DandanAnimeID:   req.DandanAnimeID,
					SampleFileTitle: extractSampleFileTitle(signals),
					SubjectType:     st,
					Manual:          true,
				})
			}
		}
		epID, epTitle, epSort, epConflict := r.resolveEpisode(ctx, sid, epQuery, siblingMinEp, epOpts, budget)
		return AttributionResult{
			SubjectID:    &sid,
			SubjectTitle: chosenTitle,
			EpisodeID:    epID,
			EpisodeTitle: epTitle,
			EpisodeSort:  epSort,
			Conflict:     epConflict,
			Source:       AttribManualOverride,
		}
	}

	allowedTypes := []int{2}
	if signals != nil {
		allowedTypes = signals.CategoryHint.PrimaryBangumiTypes()
	}

	// 2. Per-episode local cache (manual always honored; non-manual auto-cache validates allowedTypes & self-heals legacy rows)
	if r.cache != nil && req.CacheKey != "" {
		if cached, ok := r.cache.LoadAttribution(req.CacheKey); ok && cached.SubjectID > 0 {
			compatible := cached.Manual || r.isAutoCacheTypeCompatible(
				ctx,
				cached.SubjectType,
				cached.SubjectID,
				allowedTypes,
				budget,
				func(verifiedType int) {
					r.cache.SaveAttributionWithType(req.CacheKey, cached.SubjectID, cached.Title, verifiedType, false)
				},
				func() {
					r.cache.ClearAttribution(req.CacheKey)
				},
			)
			if compatible {
				sid := cached.SubjectID
				epID, epTitle, epSort, epConflict := r.resolveEpisode(ctx, sid, epQuery, siblingMinEp, epOpts, budget)
				return AttributionResult{
					SubjectID:    &sid,
					SubjectTitle: cached.Title,
					EpisodeID:    epID,
					EpisodeTitle: epTitle,
					EpisodeSort:  epSort,
					Conflict:     epConflict,
					Source:       AttribLocalCache,
				}
			}
		}
	}

	// 3. Guarded scoped FolderConsensusCache (manual always honored; non-manual validates allowedTypes)
	if r.cache != nil && req.FolderCacheKey != "" && signals != nil {
		if fc, ok := r.cache.LoadFolderConsensus(req.FolderCacheKey); ok && fc.SubjectID > 0 && shouldUseFolderEntry(fc, signals) {
			folderCompatible := fc.Manual || r.isAutoCacheTypeCompatible(
				ctx,
				fc.SubjectType,
				fc.SubjectID,
				allowedTypes,
				budget,
				func(verifiedType int) {
					updated := fc
					updated.SubjectType = verifiedType
					updated.Manual = false
					r.cache.SaveFolderConsensus(req.FolderCacheKey, updated)
				},
				func() {
					r.cache.ClearFolderConsensus(req.FolderCacheKey)
				},
			)
			if folderCompatible {
				sid := fc.SubjectID
				epID, epTitle, epSort, epConflict := r.resolveEpisode(ctx, sid, epQuery, siblingMinEp, epOpts, budget)
				if epID != nil || epHint == nil || r.comments == nil {
					return AttributionResult{
						SubjectID:    &sid,
						SubjectTitle: fc.Title,
						EpisodeID:    epID,
						EpisodeTitle: epTitle,
						EpisodeSort:  epSort,
						Conflict:     epConflict,
						Source:       AttribLocalCache,
					}
				}
				if epHint != nil && *epHint > 1 {
					if walkedCand, walkedEp := r.walkSequelsForEpisode(ctx, sid, *epHint, siblingMinEp, signals.MediaFormHint, budget); walkedCand != nil && walkedEp != nil {
						wsid := walkedCand.SubjectID
						if req.CacheKey != "" {
							r.cache.SaveAttributionWithTTL(req.CacheKey, wsid, walkedCand.Title, subjectTypeValue(walkedCand), false, computeAutoCacheTTL(walkedCand.Date, false))
						}
						wid := walkedEp.ID
						wsort := extractSortPtr(*walkedEp)
						return AttributionResult{
							SubjectID:    &wsid,
							SubjectTitle: walkedCand.Title,
							EpisodeID:    &wid,
							EpisodeTitle: episodeTitleOrName(*walkedEp),
							EpisodeSort:  wsort,
							Conflict:     false,
							Candidates:   []Candidate{*walkedCand},
							Source:       AttribLocalCache,
						}
					}
				}
			}
		}
	}

	if r.catalog == nil {
		return AttributionResult{Source: AttribNone}
	}

	dandanTitle := strings.TrimSpace(req.DandanAnimeTitle)

	// 4. Dandanplay bangumiUrl direct bridge
	if bridgedID := ExtractBangumiSubjectIDFromURL(req.DandanBangumiURL); bridgedID != nil {
		sid := *bridgedID
		var subj *Candidate
		resolvedTitle := dandanTitle
		if budget.spend() {
			s, err := r.catalog.GetSubject(ctx, sid)
			budget.markErr(err)
			if err == nil && s != nil {
				subj = s
				resolvedTitle = s.Title
			}
		}
		var bridgeTypeMismatch bool
		if !containsInt(allowedTypes, 2) {
			bridgeTypeMismatch = subj == nil || subj.Type == nil || !containsInt(allowedTypes, *subj.Type)
		} else {
			bridgeTypeMismatch = subj != nil && subj.Type != nil && !containsInt(allowedTypes, *subj.Type)
		}
		if bridgeTypeMismatch {
			dandanTitle = ""
		} else {
			epID, epTitle, epSort, epConflict := r.resolveEpisode(ctx, sid, epQuery, siblingMinEp, epOpts, budget)
			if r.cache != nil {
				st := subjectTypeValue(subj)
				var airDate *string
				if subj != nil {
					airDate = subj.Date
				}
				ttl := computeAutoCacheTTL(airDate, epConflict)
				if req.CacheKey != "" {
					r.cache.SaveAttributionWithTTL(req.CacheKey, sid, resolvedTitle, st, false, ttl)
				}
				form := inferMediaForm(subj, signals)
				if canWriteFolderCache(req.FolderCacheKey, signals, form, false) {
					r.cache.SaveFolderConsensusWithTTL(req.FolderCacheKey, FolderConsensusEntry{
						SubjectID:       sid,
						Title:           resolvedTitle,
						MediaForm:       string(form),
						DandanAnimeID:   req.DandanAnimeID,
						SampleFileTitle: extractSampleFileTitle(signals),
						SubjectType:     st,
						Manual:          false,
					}, ttl)
				}
			}
			var cands []Candidate
			if subj != nil {
				cands = []Candidate{*subj}
			}
			return AttributionResult{
				SubjectID:    &sid,
				SubjectTitle: resolvedTitle,
				EpisodeID:    epID,
				EpisodeTitle: epTitle,
				EpisodeSort:  epSort,
				Conflict:     epConflict,
				Candidates:   cands,
				Source:       AttribDandanBridge,
			}
		}
	}

	// 5. Bounded multi-query search (<=3 queries, early-stop)
	var queries []string
	seenQ := make(map[string]struct{})
	addQ := func(q string) {
		t := strings.TrimSpace(q)
		if t == "" || len(queries) >= maxSearchQuery {
			return
		}
		if _, ok := seenQ[t]; ok {
			return
		}
		seenQ[t] = struct{}{}
		queries = append(queries, t)
	}
	attribSource := AttribFilenameSearch
	if dandanTitle != "" {
		addQ(dandanTitle)
		attribSource = AttribDandanBridge
	}
	if signals != nil {
		for _, q := range signals.QueryCandidates {
			addQ(q)
		}
	}
	if len(queries) == 0 {
		addQ(extract.CleanSearchKeyword(req.FileName))
	}
	if len(queries) == 0 {
		return AttributionResult{Source: AttribNone}
	}

	mergedMap := make(map[int64]Candidate)
	var mergedOrder []int64
	primaryQuery := queries[0]
	var dis DisambiguationResult

	for _, q := range queries {
		if !budget.spend() {
			break
		}
		found, err := r.searchCatalog(ctx, q, 20, allowedTypes)
		budget.markErr(err)
		if err != nil {
			continue
		}
		for _, c := range found {
			if c.SubjectID <= 0 || (c.Type != nil && !containsInt(allowedTypes, *c.Type)) {
				continue
			}
			if _, exists := mergedMap[c.SubjectID]; !exists {
				mergedMap[c.SubjectID] = c
				mergedOrder = append(mergedOrder, c.SubjectID)
			}
		}
		if len(mergedOrder) > 0 {
			pool := make([]Candidate, 0, len(mergedOrder))
			for _, id := range mergedOrder {
				pool = append(pool, mergedMap[id])
			}
			dis = DisambiguateCandidatesWithOptions(pool, primaryQuery, seasonHint, epHint, signals, allowedTypes)
			if dis.Chosen != nil && !dis.Conflict && dis.TopScore >= earlyStopScore && dis.Margin >= earlyStopMargin {
				break
			}
		}
	}

	// Optional real-drama fallback in AUTO mode when non-gateway
	if len(mergedOrder) == 0 && signals != nil && signals.CategoryHint == extract.CategoryAuto && r.supportsRelated() && budget.spend() {
		found, err := r.searchCatalog(ctx, primaryQuery, 10, []int{6})
		budget.markErr(err)
		if err == nil {
			for _, c := range found {
				if c.SubjectID > 0 && c.Type != nil && *c.Type == 6 {
					if _, exists := mergedMap[c.SubjectID]; !exists {
						mergedMap[c.SubjectID] = c
						mergedOrder = append(mergedOrder, c.SubjectID)
					}
				}
			}
			if len(mergedOrder) > 0 {
				pool := make([]Candidate, 0, len(mergedOrder))
				for _, id := range mergedOrder {
					pool = append(pool, mergedMap[id])
				}
				dis = DisambiguateCandidatesWithOptions(pool, primaryQuery, seasonHint, epHint, signals, []int{6})
			}
		}
	}

	allCands := make([]Candidate, 0, len(mergedOrder))
	for _, id := range mergedOrder {
		allCands = append(allCands, mergedMap[id])
	}
	chosen := dis.Chosen
	conflict := dis.Conflict

	// Concurrent Top-2 /episodes check when ep >= 15 and margin < 60
	var preloadedID int64
	var preloadedEps []EpisodeRef
	if chosen != nil && r.comments != nil && epHint != nil && *epHint >= 15 && len(dis.RankedTopTwo) == 2 && dis.Margin < 60 {
		if budget.spend() && budget.spend() {
			c1, c2 := dis.RankedTopTwo[0], dis.RankedTopTwo[1]
			var eps1, eps2 []EpisodeRef
			var err1, err2 error
			var wg sync.WaitGroup
			wg.Add(2)
			go func() {
				defer wg.Done()
				eps1, err1 = r.comments.ResolveEpisodes(ctx, c1.SubjectID)
			}()
			go func() {
				defer wg.Done()
				eps2, err2 = r.comments.ResolveEpisodes(ctx, c2.SubjectID)
			}()
			wg.Wait()
			budget.markErr(err1)
			budget.markErr(err2)
			m1, _, _, _ := ResolveEpisodeFromListWithOptions(eps1, epHint, true, siblingMinEp)
			m2, _, _, _ := ResolveEpisodeFromListWithOptions(eps2, epHint, true, siblingMinEp)
			if m1 != nil && m2 == nil {
				cc := c1
				chosen = &cc
				conflict = false
				preloadedID = c1.SubjectID
				preloadedEps = eps1
			} else if m2 != nil && m1 == nil {
				cc := c2
				chosen = &cc
				conflict = false
				preloadedID = c2.SubjectID
				preloadedEps = eps2
			}
		}
	}

	// Sequel walk Case A: seasonHint > 1 landed on S1
	formHint := extract.FormUnknown
	if signals != nil {
		formHint = signals.MediaFormHint
	}
	if chosen != nil && r.supportsRelated() && seasonHint != nil && *seasonHint > 1 {
		chosenSeason := 1
		if s := explicitSeasonForCandidate(*chosen); s != nil {
			chosenSeason = *s
		}
		if chosenSeason < *seasonHint {
			hops := *seasonHint - chosenSeason
			if hops > maxSequelHops {
				hops = maxSequelHops
			}
			if walked := r.walkSequelsByHops(ctx, chosen.SubjectID, hops, formHint, budget); walked != nil {
				chosen = walked
				conflict = false
				preloadedID = 0
				preloadedEps = nil
			}
		}
	}

	if chosen == nil {
		return AttributionResult{Candidates: allCands, Source: AttribNone}
	}

	var epID *int64
	var epTitle string
	var epSort *int
	var epConflict bool
	if preloadedID == chosen.SubjectID && len(preloadedEps) > 0 {
		epID, epTitle, epSort, epConflict = ResolveEpisodeFromListFull(preloadedEps, epQuery, true, siblingMinEp, epOpts.allowZero, epOpts.isSpecial, epOpts.specialIndex, epOpts.episodeDecimalHint)
	} else {
		epID, epTitle, epSort, epConflict = r.resolveEpisode(ctx, chosen.SubjectID, epQuery, siblingMinEp, epOpts, budget)
	}

	// Sequel walk Case B: episode overflow
	if epID == nil && epHint != nil && *epHint > 1 && !isSpecial && epDecimal == nil && r.supportsRelated() {
		if walkedCand, walkedEp := r.walkSequelsForEpisode(ctx, chosen.SubjectID, *epHint, siblingMinEp, formHint, budget); walkedCand != nil && walkedEp != nil {
			chosen = walkedCand
			wid := walkedEp.ID
			epID = &wid
			epTitle = episodeTitleOrName(*walkedEp)
			epSort = extractSortPtr(*walkedEp)
			conflict = false
			epConflict = false
		}
	}

	sid := chosen.SubjectID
	if !conflict && r.cache != nil {
		st := subjectTypeValue(chosen)
		ttl := computeAutoCacheTTL(chosen.Date, conflict || epConflict)
		if req.CacheKey != "" {
			r.cache.SaveAttributionWithTTL(req.CacheKey, sid, chosen.Title, st, false, ttl)
		}
		form := inferMediaForm(chosen, signals)
		if canWriteFolderCache(req.FolderCacheKey, signals, form, false) {
			r.cache.SaveFolderConsensusWithTTL(req.FolderCacheKey, FolderConsensusEntry{
				SubjectID:       sid,
				Title:           chosen.Title,
				MediaForm:       string(form),
				DandanAnimeID:   req.DandanAnimeID,
				SampleFileTitle: extractSampleFileTitle(signals),
				SubjectType:     st,
				Manual:          false,
			}, ttl)
		}
	}
	return AttributionResult{
		SubjectID:    &sid,
		SubjectTitle: chosen.Title,
		EpisodeID:    epID,
		EpisodeTitle: epTitle,
		EpisodeSort:  epSort,
		Conflict:     conflict || epConflict,
		Candidates:   allCands,
		Source:       attribSource,
	}
}

func (r *StandaloneResolver) walkSequelsByHops(
	ctx context.Context,
	startID int64,
	hops int,
	formHint extract.MediaFormHint,
	budget *httpBudget,
) *Candidate {
	currentID := startID
	visited := map[int64]bool{startID: true}
	var last *Candidate
	for step := 0; step < hops && step < maxSequelHops; step++ {
		if !budget.spend() {
			return last
		}
		rel, err := r.relatedSubjects(ctx, currentID)
		budget.markErr(err)
		if err != nil {
			return last
		}
		next := pickBestSequel(rel, visited, formHint)
		if next == nil {
			return last
		}
		visited[next.ID] = true
		currentID = next.ID
		var cand *Candidate
		if budget.spend() {
			s, serr := r.catalog.GetSubject(ctx, next.ID)
			budget.markErr(serr)
			if serr == nil && s != nil {
				cand = s
			}
		}
		if cand == nil {
			t := next.Type
			cand = &Candidate{SubjectID: next.ID, Title: next.DisplayTitle(), Type: &t}
		}
		last = cand
	}
	return last
}

func (r *StandaloneResolver) walkSequelsForEpisode(
	ctx context.Context,
	startID int64,
	episodeNumber int,
	siblingMinEp *int,
	formHint extract.MediaFormHint,
	budget *httpBudget,
) (*Candidate, *EpisodeRef) {
	if !r.supportsRelated() || r.comments == nil {
		return nil, nil
	}
	currentID := startID
	visited := map[int64]bool{startID: true}
	for step := 0; step < maxSequelHops; step++ {
		if !budget.spend() {
			return nil, nil
		}
		rel, err := r.relatedSubjects(ctx, currentID)
		budget.markErr(err)
		if err != nil {
			return nil, nil
		}
		next := pickBestSequel(rel, visited, formHint)
		if next == nil {
			return nil, nil
		}
		visited[next.ID] = true
		currentID = next.ID
		if !budget.spend() {
			return nil, nil
		}
		eps, eerr := r.comments.ResolveEpisodes(ctx, next.ID)
		budget.markErr(eerr)
		if eerr != nil {
			continue
		}
		epHint := episodeNumber
		epID, _, _, _ := ResolveEpisodeFromListWithOptions(eps, &epHint, true, siblingMinEp)
		if epID != nil {
			for i := range eps {
				if eps[i].ID == *epID {
					t := next.Type
					cand := &Candidate{SubjectID: next.ID, Title: next.DisplayTitle(), Type: &t}
					epCopy := eps[i]
					return cand, &epCopy
				}
			}
		}
	}
	return nil, nil
}

func pickBestSequel(rel []RelatedSubject, visited map[int64]bool, formHint extract.MediaFormHint) *RelatedSubject {
	var sequels []RelatedSubject
	for _, item := range rel {
		if item.Relation == "续集" && item.ID > 0 && !visited[item.ID] {
			sequels = append(sequels, item)
		}
	}
	if len(sequels) == 0 {
		return nil
	}
	sort.Slice(sequels, func(i, j int) bool {
		di := strings.TrimSpace(sequels[i].Date)
		dj := strings.TrimSpace(sequels[j].Date)
		if (di == "") != (dj == "") {
			return di != ""
		}
		if di != dj {
			return di < dj
		}
		return sequels[i].ID < sequels[j].ID
	})
	if len(sequels) == 1 {
		return &sequels[0]
	}
	wantMovie := formHint == extract.FormMovie
	for i := range sequels {
		t := sequels[i].DisplayTitle() + " " + sequels[i].Name
		isMovie := strings.Contains(t, "剧场版") || strings.Contains(t, "劇場版") || strings.Contains(strings.ToLower(t), "movie")
		if isMovie == wantMovie {
			return &sequels[i]
		}
	}
	return &sequels[0]
}

type episodeResolveOpts struct {
	allowZero          bool
	isSpecial          bool
	specialIndex       *int
	episodeDecimalHint *float64
}

func (r *StandaloneResolver) resolveEpisode(
	ctx context.Context,
	subjectID int64,
	epHint *int,
	siblingMinEp *int,
	opts episodeResolveOpts,
	budget *httpBudget,
) (*int64, string, *int, bool) {
	if r.comments == nil || subjectID <= 0 || !budget.spend() {
		return nil, "", nil, false
	}
	eps, err := r.comments.ResolveEpisodes(ctx, subjectID)
	budget.markErr(err)
	if err != nil || len(eps) == 0 {
		return nil, "", nil, false
	}
	return ResolveEpisodeFromListFull(eps, epHint, true, siblingMinEp, opts.allowZero, opts.isSpecial, opts.specialIndex, opts.episodeDecimalHint)
}

func matchesExactFloat(v float64, target float64) bool {
	return !math.IsNaN(v) && !math.IsInf(v, 0) && math.Abs(v-target) < 1e-6
}

func matchesExactFloatPtr(v *float64, target float64) bool {
	return v != nil && matchesExactFloat(*v, target)
}

func exactPositiveInt(v float64) (int, bool) {
	if math.IsNaN(v) || math.IsInf(v, 0) || v <= 0 || v >= float64(math.MaxInt32) {
		return 0, false
	}
	if math.Trunc(v) != v {
		return 0, false
	}
	return int(v), true
}

func episodeTitleOrName(ep EpisodeRef) string {
	if ep.NameCN != "" {
		return ep.NameCN
	}
	return ep.Name
}

func extractSortPtr(ep EpisodeRef) *int {
	if ep.Ep != nil {
		if v, ok := exactPositiveInt(*ep.Ep); ok {
			return &v
		}
	}
	if v, ok := exactPositiveInt(ep.Sort); ok {
		return &v
	}
	return nil
}

// ResolveEpisodeFromList preserves the strict 2-arg parity entry point (allowCumulativeSortFallback=false).
func ResolveEpisodeFromList(eps []EpisodeRef, epHint *int) (*int64, string, *int, bool) {
	return ResolveEpisodeFromListWithOptions(eps, epHint, false, nil)
}

// ResolveEpisodeFromListWithOptions implements 3-stage coordinate mapping:
// 1. Exact ep match -> 2. Exact cumulative sort match -> 3. Relative sibling offset (ep - siblingMin + 1)
// plus single-episode movie fallback when epHint == nil.
func ResolveEpisodeFromListWithOptions(
	eps []EpisodeRef,
	epHint *int,
	allowCumulativeSortFallback bool,
	siblingMinEpisode *int,
) (*int64, string, *int, bool) {
	return ResolveEpisodeFromListFull(eps, epHint, allowCumulativeSortFallback, siblingMinEpisode, false, false, nil, nil)
}

func ResolveEpisodeFromListFull(
	eps []EpisodeRef,
	epHint *int,
	allowCumulativeSortFallback bool,
	siblingMinEpisode *int,
	allowZero bool,
	isSpecial bool,
	specialIndex *int,
	episodeDecimalHint *float64,
) (*int64, string, *int, bool) {
	var regular []EpisodeRef
	var specials []EpisodeRef
	for _, ep := range eps {
		if ep.ID <= 0 {
			continue
		}
		switch ep.Type {
		case 0:
			regular = append(regular, ep)
		case 1:
			specials = append(specials, ep)
		}
	}

	if isSpecial {
		if specialIndex == nil || *specialIndex <= 0 {
			return nil, "", nil, false
		}
		idx := *specialIndex
		var matches []EpisodeRef
		for _, ep := range specials {
			if ep.Ep != nil {
				if v, ok := exactPositiveInt(*ep.Ep); ok && v == idx {
					matches = append(matches, ep)
				}
			}
		}
		if len(matches) == 0 {
			for _, ep := range specials {
				if v, ok := exactPositiveInt(ep.Sort); ok && v == idx {
					matches = append(matches, ep)
				}
			}
		}
		if len(matches) == 1 {
			m := matches[0]
			id := m.ID
			return &id, episodeTitleOrName(m), extractSortPtr(m), false
		}
		if len(matches) > 1 {
			return nil, "", nil, true
		}
		return nil, "", nil, false
	}

	if episodeDecimalHint != nil && !math.IsNaN(*episodeDecimalHint) && !math.IsInf(*episodeDecimalHint, 0) && *episodeDecimalHint > 0 {
		target := *episodeDecimalHint
		var matches []EpisodeRef
		for _, ep := range regular {
			if matchesExactFloatPtr(ep.Ep, target) || matchesExactFloat(ep.Sort, target) {
				matches = append(matches, ep)
			}
		}
		if len(matches) == 0 {
			for _, ep := range specials {
				if matchesExactFloatPtr(ep.Ep, target) || matchesExactFloat(ep.Sort, target) {
					matches = append(matches, ep)
				}
			}
		}
		if len(matches) == 1 {
			m := matches[0]
			id := m.ID
			return &id, episodeTitleOrName(m), extractSortPtr(m), false
		}
		if len(matches) > 1 {
			return nil, "", nil, true
		}
		return nil, "", nil, false
	}

	if epHint != nil {
		if *epHint == 0 && allowZero {
			var matches []EpisodeRef
			for _, ep := range regular {
				if matchesExactFloatPtr(ep.Ep, 0) || matchesExactFloat(ep.Sort, 0) {
					matches = append(matches, ep)
				}
			}
			if len(matches) == 0 {
				for _, ep := range specials {
					if matchesExactFloatPtr(ep.Ep, 0) || matchesExactFloat(ep.Sort, 0) {
						matches = append(matches, ep)
					}
				}
			}
			if len(matches) == 1 {
				m := matches[0]
				id := m.ID
				zero := 0
				return &id, episodeTitleOrName(m), &zero, false
			}
			if len(matches) > 1 {
				return nil, "", nil, true
			}
			return nil, "", nil, false
		}
		if *epHint <= 0 {
			return nil, "", nil, false
		}
		target := *epHint
		matchByEp := func(coord int) []EpisodeRef {
			var m []EpisodeRef
			for _, ep := range regular {
				if ep.Ep != nil {
					if v, ok := exactPositiveInt(*ep.Ep); ok && v == coord {
						m = append(m, ep)
					}
				}
			}
			return m
		}
		matchBySort := func(coord int) []EpisodeRef {
			var m []EpisodeRef
			for _, ep := range regular {
				if v, ok := exactPositiveInt(ep.Sort); ok && v == coord {
					m = append(m, ep)
				}
			}
			return m
		}

		matches := matchByEp(target)
		if len(matches) == 0 && allowCumulativeSortFallback {
			matches = matchBySort(target)
		}
		if len(matches) == 0 && allowCumulativeSortFallback && siblingMinEpisode != nil && *siblingMinEpisode > 1 {
			rel := target - *siblingMinEpisode + 1
			maxEp := 0
			for _, ep := range regular {
				if ep.Ep != nil {
					if v, ok := exactPositiveInt(*ep.Ep); ok && v > maxEp {
						maxEp = v
					}
				}
			}
			if rel >= 1 && rel <= maxEp {
				matches = matchByEp(rel)
			}
		}

		if len(matches) == 1 {
			m := matches[0]
			id := m.ID
			s := extractSortPtr(m)
			if s == nil {
				v := target
				s = &v
			}
			return &id, episodeTitleOrName(m), s, false
		}
		if len(matches) > 1 {
			return nil, "", nil, true
		}
		return nil, "", nil, false
	}

	if len(regular) > 0 {
		ep := regular[0]
		id := ep.ID
		return &id, episodeTitleOrName(ep), extractSortPtr(ep), false
	}
	return nil, "", nil, false
}
