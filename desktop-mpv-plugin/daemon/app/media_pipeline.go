package app

import (
	"context"
	"encoding/json"
	"fmt"
	"net/url"
	"os"
	stdpath "path"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/bangumi"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/config"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/dandan"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/extract"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/match"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/osd"
)

const maxDesktopSiblingVideoFiles = 250

var desktopVideoExtensions = map[string]struct{}{
	".mkv": {}, ".mp4": {}, ".m4v": {}, ".avi": {}, ".mov": {}, ".wmv": {},
	".flv": {}, ".webm": {}, ".ts": {}, ".m2ts": {}, ".mts": {}, ".rmvb": {},
	".rm": {}, ".mpg": {}, ".mpeg": {}, ".vob": {}, ".ogm": {}, ".3gp": {},
}

// DesensitizeLogicalPath strips URL credentials, host, query, and fragment while
// decoding percent-escapes and preserving literal '+' characters (e.g. "1.旧TV+剧场版").
func DesensitizeLogicalPath(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return ""
	}
	if strings.Contains(trimmed, "://") {
		u, err := url.Parse(trimmed)
		if err != nil {
			return ""
		}
		rawPath := u.RawPath
		if rawPath == "" {
			rawPath = u.Path
		}
		decoded, err := url.PathUnescape(rawPath)
		if err != nil {
			decoded = rawPath
		}
		decoded = strings.ReplaceAll(decoded, "\\", "/")
		return strings.Trim(decoded, "/")
	}
	slashed := strings.ReplaceAll(trimmed, "\\", "/")
	return strings.TrimLeft(slashed, "/")
}

// ExtractDisplayFileName returns the decoded filename (preserving '+' and stripping query/fragment)
// for both HTTP(S)/WebDAV URLs and local filesystem paths.
func ExtractDisplayFileName(mediaPath, logicalPath string) string {
	if strings.Contains(mediaPath, "://") && logicalPath != "" {
		base := stdpath.Base(logicalPath)
		if base != "" && base != "." && base != "/" {
			return base
		}
	}
	return filepath.Base(mediaPath)
}

type mediaPipelineContext struct {
	logicalPath    string
	fileName       string
	signals        extract.MediaIdentitySignals
	folderCacheKey string
	epHint         *int
	seasonHint     *int
}

func buildMediaPipelineContext(mediaPath string) mediaPipelineContext {
	logicalPath := DesensitizeLogicalPath(mediaPath)
	fileName := ExtractDisplayFileName(mediaPath, logicalPath)
	siblings := CollectLocalSiblingVideoNames(mediaPath)
	signals := extract.ParseMediaIdentitySignals(fileName, logicalPath, siblings)
	folderCacheKey := bangumi.BuildScopedFolderCacheKey("DESKTOP", signals.NormalizedParentDir)
	epHint := signals.EpisodeHint
	if epHint == nil && !signals.IsSpecial && signals.EpisodeDecimalHint == nil {
		epHint = extract.ExtractEpisode(fileName)
	}
	seasonHint := signals.SeasonHint
	if seasonHint == nil {
		seasonHint = extract.ExtractSeason(fileName)
	}
	return mediaPipelineContext{
		logicalPath:    logicalPath,
		fileName:       fileName,
		signals:        signals,
		folderCacheKey: folderCacheKey,
		epHint:         epHint,
		seasonHint:     seasonHint,
	}
}

// CollectLocalSiblingVideoNames reads sibling video filenames from a local or mounted
// directory (up to 250 entries) without performing any network I/O.
func CollectLocalSiblingVideoNames(mediaPath string) []string {
	trimmed := strings.TrimSpace(mediaPath)
	if trimmed == "" || strings.Contains(trimmed, "://") {
		return nil
	}
	dir := filepath.Dir(trimmed)
	if dir == "" || dir == "." {
		return nil
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		return nil
	}
	siblings := make([]string, 0, min(len(entries), maxDesktopSiblingVideoFiles))
	for _, entry := range entries {
		if entry.IsDir() {
			continue
		}
		name := entry.Name()
		ext := strings.ToLower(filepath.Ext(name))
		if _, ok := desktopVideoExtensions[ext]; !ok {
			continue
		}
		siblings = append(siblings, name)
		if len(siblings) >= maxDesktopSiblingVideoFiles {
			break
		}
	}
	return siblings
}

func stableCacheKeyForPath(mediaPath string) (string, int64, string) {
	if mediaPath == "" {
		return mediaPath, 0, ""
	}
	if info, err := os.Stat(mediaPath); err == nil && !info.IsDir() {
		if sz, md5Hex, herr := dandan.HashFilePrefixMD5(mediaPath); herr == nil {
			return fmt.Sprintf("%s:%d:%s", mediaPath, sz, md5Hex), sz, md5Hex
		}
	}
	return mediaPath, 0, ""
}

func (e *Engine) onMediaLoaded(ctx context.Context, path string) {
	e.fileTransitioning = false
	e.cancelActiveFile()
	e.fileGen++
	gen := e.fileGen

	e.restoreSecondaryAssOverride(ctx)
	e.cleanupTempAss()
	_ = e.ipc.RemoveOSDOverlay(ctx, osd.OverlayIDDanmaku)

	// Re-sync track-list, sid, and secondary-sid on fresh file (do NOT blind sub-remove old ID on new file!)
	e.hasKnownTrackList = false
	e.tracks = nil
	e.danmakuSid = 0
	if raw, err := e.ipc.GetPropertyRaw(ctx, "sid"); err == nil {
		e.applySid(raw)
	}
	if raw, err := e.ipc.GetPropertyRaw(ctx, "secondary-sid"); err == nil {
		e.applySecondarySid(raw)
	}
	if raw, err := e.ipc.GetPropertyRaw(ctx, "track-list"); err == nil {
		e.applyTrackList(ctx, raw)
	}
	if e.danmakuSid > 0 {
		e.removeDanmakuTrack(ctx)
	} else {
		_ = e.ipc.SetProperty(ctx, "user-data/uvu-danmaku-sid", 0)
	}
	if raw, err := e.ipc.GetPropertyRaw(ctx, "time-pos"); err == nil {
		var tp float64
		if json.Unmarshal(raw, &tp) == nil {
			e.anchorTimeSec = tp
			e.anchorWall = time.Now()
		}
	}

	e.currentPath = path
	e.cacheKey = path
	e.manualDanmakuEpoch = 0
	e.manualAttrEpoch = 0
	e.searchEpoch = 0
	e.entries = nil
	e.prepared = nil
	e.sessionOffsetSec = config.ClampOffsetSec(e.cfg.DanmakuOffsetSec)
	e.officialShiftSec = 0
	e.matchTitle = ""
	e.matchMethod = ""
	e.dandanAnimeTitle = ""
	e.dandanAnimeID = 0
	e.dandanBangumiURL = ""
	e.visibleDmCount = 0
	e.lastOsdSentData = ""
	e.commentsState = osd.CommentsState{Tab: osd.TabEpisodeComments}
	mctx := buildMediaPipelineContext(path)
	initialKw := extract.CleanSearchKeyword(mctx.fileName)
	if len(mctx.signals.QueryCandidates) > 0 {
		initialKw = mctx.signals.QueryCandidates[0]
	}
	e.searchState = osd.ManualSearchState{
		Target:  osd.SearchTargetDanmaku,
		Keyword: initialKw,
	}
	e.syncSearchKeywordProp(ctx)
	e.hudMode = osd.HUDNone
	_ = e.ipc.RemoveOSDOverlay(ctx, osd.OverlayIDHud)
	_ = e.ipc.SetProperty(ctx, "user-data/uvu-hud-mode", string(osd.HUDNone))

	e.refreshRenderMode(ctx)
	e.syncDebugState(ctx, true)

	fileCtx, cancel := context.WithCancel(ctx)
	e.fileCtx = fileCtx
	e.fileCancel = cancel
	go e.loadPluginPipeline(ctx, fileCtx, gen, path, e.manualDanmakuEpoch, e.manualAttrEpoch)
}

func (e *Engine) applyAttributionState(
	attrib bangumi.AttributionResult,
	threads []bangumi.EpisodeCommentThread,
	loadErr string,
	clearReviews bool,
	overrideConflict *bool,
) {
	e.commentsState.Loading = false
	e.commentsState.SubjectID = attrib.SubjectID
	e.commentsState.SubjectTitle = attrib.SubjectTitle
	e.commentsState.EpisodeID = attrib.EpisodeID
	e.commentsState.EpisodeTitle = attrib.EpisodeTitle
	e.commentsState.EpisodeSort = attrib.EpisodeSort
	e.commentsState.AttributionSrc = attrib.Source
	if overrideConflict != nil {
		e.commentsState.Conflict = *overrideConflict
	} else {
		e.commentsState.Conflict = attrib.Conflict
	}
	e.commentsState.Threads = threads
	if clearReviews {
		e.commentsState.Reviews = nil
	}
	e.commentsState.ErrorText = loadErr
}

func (e *Engine) loadPluginPipeline(runCtx, ctx context.Context, gen int64, mediaPath string, startDmEpoch, startAttrEpoch int64) {
	mctx := buildMediaPipelineContext(mediaPath)
	fileName := mctx.fileName
	signals := mctx.signals
	folderCacheKey := mctx.folderCacheKey

	var entries []dandan.CommentEntry
	var matchTitle string
	var matchMethod string
	var dandanTitle string
	var dandanAnimeID int64
	var dandanBangumiURL string
	var officialShift int
	epHint := mctx.epHint
	seasonHint := mctx.seasonHint

	// 1) Local Bili XML sidecar check BEFORE computing 16MB file hash (zero wasted disk I/O)
	if e.cfg.LocalBiliXmlSidecar {
		if sidecar := dandan.FindSidecarXML(mediaPath); sidecar != "" {
			if raw, err := os.ReadFile(sidecar); err == nil {
				entries = dandan.ParseBiliXML(string(raw))
				matchTitle = filepath.Base(sidecar)
				matchMethod = "BILI_XML"
			}
		}
	}

	var cacheKey string
	var fileSize int64
	var fileHash string
	hashComputed := false
	ensureCacheKey := func() (string, int64, string) {
		if !hashComputed {
			cacheKey, fileSize, fileHash = stableCacheKeyForPath(mediaPath)
			hashComputed = true
		}
		return cacheKey, fileSize, fileHash
	}

	// Push sidecar danmaku immediately before computing hash for Bangumi attribution!
	pushedDanmaku := false
	pushDanmakuNow := func(ck string) {
		if len(entries) == 0 || ctx.Err() != nil {
			return
		}
		pushedDanmaku = true
		entriesSnap := entries
		shiftSnap := officialShift
		matchTitleSnap := matchTitle
		matchMethodSnap := matchMethod
		dandanTitleSnap := dandanTitle
		dandanAnimeIDSnap := dandanAnimeID
		dandanBangumiURLSnap := dandanBangumiURL
		e.sendAsync(ctx, asyncMsg{
			gen: gen,
			fn: func() {
				if ck != "" {
					e.cacheKey = ck
				}
				if e.manualDanmakuEpoch != startDmEpoch {
					return
				}
				e.entries = entriesSnap
				e.prepared = nil
				e.assDirty = true
				if shiftSnap != 0 {
					e.officialShiftSec = float64(shiftSnap)
					e.sessionOffsetSec = config.ClampOffsetSec(e.cfg.DanmakuOffsetSec + float64(shiftSnap))
				}
				e.matchTitle = matchTitleSnap
				e.matchMethod = matchMethodSnap
				e.dandanAnimeTitle = dandanTitleSnap
				e.dandanAnimeID = dandanAnimeIDSnap
				if dandanBangumiURLSnap != "" {
					e.dandanBangumiURL = dandanBangumiURLSnap
				}
				e.refreshRenderMode(runCtx)
				e.showToast(runCtx, fmt.Sprintf("已加载弹幕 %d 条 (%s)", len(entriesSnap), matchMethodSnap))
				if e.hudMode == osd.HUDComments && e.commentsState.SubjectID == nil && !e.commentsState.Loading {
					e.reloadCommentsAttribution(runCtx)
				}
			},
		})
	}
	if len(entries) > 0 {
		pushDanmakuNow("")
	}

	if len(entries) == 0 {
		ensureCacheKey()
	}

	// 2) Persisted manual / auto per-episode danmaku cache
	if len(entries) == 0 && e.cache != nil {
		manual, ok := e.cache.LoadManualDanmaku(cacheKey)
		if !ok && cacheKey != mediaPath {
			manual, ok = e.cache.LoadManualDanmaku(mediaPath)
		}
		if ok {
			if c, err := e.dandan.Comments(ctx, manual.EpisodeID, true); err == nil {
				entries = c
				matchTitle = manual.AnimeTitle + " - " + manual.EpisodeTitle
				dandanTitle = manual.AnimeTitle
				dandanAnimeID = manual.AnimeID
				if manual.MatchMethod != "" {
					matchMethod = manual.MatchMethod
				} else {
					matchMethod = "MANUAL"
				}
			}
		}
	}

	// 2.5) FolderDanmakuBinding propagation (safe guarded folder-level danmaku reuse)
	if len(entries) == 0 && e.cache != nil && folderCacheKey != "" {
		if fb, ok := e.cache.LoadFolderDanmaku(folderCacheKey); ok && bangumi.ShouldUseFolderDanmakuBinding(fb, &signals) {
			if bgmAnime, err := e.dandan.Bangumi(ctx, fb.AnimeID); err == nil && bgmAnime != nil {
				eps := make([]match.Episode, len(bgmAnime.Episodes))
				for i, ep := range bgmAnime.Episodes {
					num := ep.EpisodeNumber
					eps[i] = match.Episode{EpisodeID: ep.EpisodeID, EpisodeNumber: &num, EpisodeTitle: ep.EpisodeTitle}
				}
				if located := match.LocateEpisodeForFolderBinding(eps, fileName, epHint, int64(fb.EpisodeOffset), signals.SiblingMinEpisode, signals.IsSpecial, signals.SpecialIndex, signals.EpisodeDecimalHint); located != nil {
					if c, cerr := e.dandan.Comments(ctx, located.EpisodeID, true); cerr == nil {
						entries = c
						matchTitle = bgmAnime.AnimeTitle + " - " + located.EpisodeTitle
						dandanTitle = bgmAnime.AnimeTitle
						dandanAnimeID = bgmAnime.AnimeID
						dandanBangumiURL = bgmAnime.BangumiURL
						if fb.Manual {
							matchMethod = "MANUAL"
						} else {
							matchMethod = "DANDANPLAY_DATABASE"
						}
					}
				}
			}
		}
	}

	// 3) Dandanplay v2 Hash match (including safe disambiguation of !isMatched candidates)
	if len(entries) == 0 && fileHash != "" {
		if mr, err := e.dandan.Match(ctx, fileName, fileHash, fileSize); err == nil && len(mr.Matches) > 0 {
			var best *dandan.MatchResult
			if mr.IsMatched {
				b := mr.Matches[0]
				best = &b
			} else {
				cands := make([]match.DandanMatchCandidate, len(mr.Matches))
				for i, m := range mr.Matches {
					cands[i] = match.DandanMatchCandidate{
						EpisodeID:    m.EpisodeID,
						AnimeID:      m.AnimeID,
						AnimeTitle:   m.AnimeTitle,
						EpisodeTitle: m.EpisodeTitle,
						Type:         m.Type,
						Shift:        m.Shift,
					}
				}
				if dis := match.DisambiguateDandanMatches(cands, fileName, &signals, seasonHint, epHint); dis != nil {
					best = &dandan.MatchResult{
						EpisodeID:    dis.EpisodeID,
						AnimeID:      dis.AnimeID,
						AnimeTitle:   dis.AnimeTitle,
						EpisodeTitle: dis.EpisodeTitle,
						Type:         dis.Type,
						Shift:        dis.Shift,
					}
				}
			}
			if best != nil {
				if c, cerr := e.dandan.Comments(ctx, best.EpisodeID, true); cerr == nil {
					entries = c
					matchTitle = best.AnimeTitle + " - " + best.EpisodeTitle
					dandanTitle = best.AnimeTitle
					dandanAnimeID = best.AnimeID
					officialShift = best.Shift
					matchMethod = "HASH"
					if e.cache != nil && epHint != nil && *epHint > 0 && bangumi.CanWriteFolderDanmakuBinding(folderCacheKey, &signals, *epHint, *epHint) {
						e.cache.SaveFolderDanmaku(folderCacheKey, bangumi.FolderDanmakuBinding{
							AnimeID:         best.AnimeID,
							AnimeTitle:      best.AnimeTitle,
							EpisodeOffset:   0,
							MediaForm:       string(signals.MediaFormHint),
							SampleFileTitle: extract.ParseMediaIdentitySignals(signals.FileName, "", nil).SeriesRoot,
							Manual:          false,
						}, bangumi.DefaultAutoCacheTTL)
					}
				}
			}
		}
	}

	searchDandanByKeywords := func(keywords []string, targetBangumiSubjectID int64) {
		// If targetBangumiSubjectID is provided, first attempt exact bangumiId bridge across searchAnime results
		if targetBangumiSubjectID > 0 {
			for _, kw := range keywords {
				if strings.TrimSpace(kw) == "" {
					continue
				}
				animes, err := e.dandan.SearchAnime(ctx, kw)
				if err != nil || len(animes) == 0 {
					continue
				}
				var bridged []dandan.AnimeSummary
				for _, a := range animes {
					if bid, perr := strconv.ParseInt(strings.TrimSpace(a.BangumiID), 10, 64); perr == nil && bid == targetBangumiSubjectID {
						bridged = append(bridged, a)
					}
				}
				if len(bridged) == 1 {
					if bgmAnime, berr := e.dandan.Bangumi(ctx, bridged[0].AnimeID); berr == nil && bgmAnime != nil {
						eps := make([]match.Episode, len(bgmAnime.Episodes))
						for i, ep := range bgmAnime.Episodes {
							num := ep.EpisodeNumber
							eps[i] = match.Episode{EpisodeID: ep.EpisodeID, EpisodeNumber: &num, EpisodeTitle: ep.EpisodeTitle}
						}
						if located := match.LocateEpisodeWithHints(eps, fileName, epHint, nil, 0, false, true, signals.SiblingMinEpisode, signals.IsSpecial, signals.SpecialIndex, signals.EpisodeDecimalHint); located != nil {
							if c, cerr := e.dandan.Comments(ctx, located.EpisodeID, true); cerr == nil {
								entries = c
								matchTitle = bgmAnime.AnimeTitle + " - " + located.EpisodeTitle
								dandanTitle = bgmAnime.AnimeTitle
								dandanAnimeID = bgmAnime.AnimeID
								dandanBangumiURL = bgmAnime.BangumiURL
								matchMethod = "BANGUMI_DATABASE"
								return
							}
						}
					}
				}
			}
		}
		for _, kw := range keywords {
			if strings.TrimSpace(kw) == "" {
				continue
			}
			animes, err := e.dandan.SearchAnime(ctx, kw)
			if err != nil || len(animes) == 0 {
				continue
			}
			converted := make([]match.Anime, len(animes))
			for i, a := range animes {
				converted[i] = match.Anime{AnimeID: a.AnimeID, AnimeTitle: a.AnimeTitle, Type: a.Type}
			}
			sel := match.SelectAnimeForFileNameSearchDetailed(converted, seasonHint, signals.ArcSubtitle, signals.MediaFormHint, kw, signals.PartHint)
			if sel == nil {
				continue
			}
			bgmAnime, err := e.dandan.Bangumi(ctx, sel.Anime.AnimeID)
			if err != nil || bgmAnime == nil {
				continue
			}
			eps := make([]match.Episode, len(bgmAnime.Episodes))
			for i, ep := range bgmAnime.Episodes {
				num := ep.EpisodeNumber
				eps[i] = match.Episode{EpisodeID: ep.EpisodeID, EpisodeNumber: &num, EpisodeTitle: ep.EpisodeTitle}
			}
			if located := match.LocateEpisodeWithHints(eps, fileName, epHint, nil, 0, false, true, signals.SiblingMinEpisode, signals.IsSpecial, signals.SpecialIndex, signals.EpisodeDecimalHint); located != nil {
				if c, cerr := e.dandan.Comments(ctx, located.EpisodeID, true); cerr == nil {
					entries = c
					matchTitle = bgmAnime.AnimeTitle + " - " + located.EpisodeTitle
					dandanTitle = bgmAnime.AnimeTitle
					dandanAnimeID = bgmAnime.AnimeID
					dandanBangumiURL = bgmAnime.BangumiURL
					matchMethod = "FILENAME_SEARCH"
					return
				}
			}
		}
	}

	// 4) Multi-query MediaIdentitySignals filename search fallback
	if len(entries) == 0 {
		kws := append([]string{}, signals.QueryCandidates...)
		if fallback := extract.CleanSearchKeyword(fileName); fallback != "" {
			kws = append(kws, fallback)
		}
		searchDandanByKeywords(kws, 0)
	}

	if ctx.Err() != nil {
		return
	}

	// Push Danmaku immediately to main loop BEFORE fetching bangumiUrl metadata!
	if len(entries) > 0 && !pushedDanmaku {
		pushDanmakuNow(cacheKey)
	}

	// Fetch bangumiUrl AFTER danmaku is already displayed (uses 10-min in-memory cache)
	if dandanAnimeID > 0 && dandanBangumiURL == "" {
		if bgmAnime, err := e.dandan.Bangumi(ctx, dandanAnimeID); err == nil && bgmAnime != nil {
			dandanBangumiURL = bgmAnime.BangumiURL
			if dandanBangumiURL != "" {
				urlCopy := dandanBangumiURL
				e.sendAsync(ctx, asyncMsg{
					gen: gen,
					fn: func() {
						e.dandanBangumiURL = urlCopy
					},
				})
			}
		}
	}

	// 5) Lazy Bangumi attribution: only run eagerly when Danmaku did not match (needed for reverse-rescue).
	// When Danmaku already matched (including local .xml sidecar), skip 16 MiB hash & Bangumi HTTP until
	// the user opens Comments HUD (`openCommentsHUD` triggers `reloadCommentsAttribution` lazily using dandanAnimeID/URL).
	if e.cfg.BangumiCommentsEnabled && len(entries) == 0 {
		ensureCacheKey()
		sigCopy := signals
		attrib := e.resolver.Resolve(ctx, bangumi.AttributionRequest{
			CacheKey:         cacheKey,
			FileName:         fileName,
			DandanAnimeTitle: dandanTitle,
			DandanAnimeID:    dandanAnimeID,
			DandanBangumiURL: dandanBangumiURL,
			EpisodeHint:      epHint,
			SeasonHint:       seasonHint,
			Signals:          &sigCopy,
			FolderCacheKey:   folderCacheKey,
		})

		// Reverse rescue: Bangumi subjectId exact bridge first, then official title fallback
		if len(entries) == 0 && attrib.SubjectID != nil && !attrib.Conflict && strings.TrimSpace(attrib.SubjectTitle) != "" {
			searchDandanByKeywords([]string{attrib.SubjectTitle}, *attrib.SubjectID)
			if len(entries) > 0 {
				pushDanmakuNow(cacheKey)
			}
		}

		var threads []bangumi.EpisodeCommentThread
		var loadErr string
		if attrib.EpisodeID != nil && *attrib.EpisodeID > 0 {
			th, err := e.comments.GetEpisodeComments(ctx, *attrib.EpisodeID)
			if err != nil {
				loadErr = err.Error()
			} else {
				threads = th
			}
		}
		if ctx.Err() != nil {
			return
		}
		e.sendAsync(ctx, asyncMsg{
			gen: gen,
			fn: func() {
				if e.cacheKey == mediaPath && cacheKey != "" {
					e.cacheKey = cacheKey
				}
				if e.manualAttrEpoch != startAttrEpoch {
					return
				}
				e.applyAttributionState(attrib, threads, loadErr, false, nil)
				if e.hudMode == osd.HUDComments {
					e.renderHUD(runCtx)
				}
			},
		})
	}

	// Lightweight shortcut discovery OSD hint when auto-match finds no danmaku
	if len(entries) == 0 && ctx.Err() == nil {
		e.sendAsync(ctx, asyncMsg{
			gen: gen,
			fn: func() {
				if e.manualDanmakuEpoch == startDmEpoch && len(e.entries) == 0 {
					e.showToast(runCtx, "未自动匹配到弹幕 · 按 M 手动匹配 / C 评论 / D 开关")
				}
			},
		})
	}
}

func (e *Engine) reloadCommentsAttribution(ctx context.Context) {
	e.commentsState.Loading = true
	e.commentsState.ErrorText = ""
	e.renderHUD(ctx)
	gen := e.fileGen
	attrEpoch := e.manualAttrEpoch
	path := e.currentPath
	ck := e.cacheKey
	dTitle := e.dandanAnimeTitle
	if dTitle == "" {
		dTitle = strings.Split(e.matchTitle, " - ")[0]
	}
	dAnimeID := e.dandanAnimeID
	dBangumiURL := e.dandanBangumiURL
	fctx := e.activeFileCtx(ctx)
	go func() {
		if ck == path && path != "" {
			ck, _, _ = stableCacheKeyForPath(path)
		}
		mctx := buildMediaPipelineContext(path)
		sigCopy := mctx.signals
		if dBangumiURL == "" && dAnimeID > 0 {
			if bgm, err := e.dandan.Bangumi(fctx, dAnimeID); err == nil && bgm != nil {
				dBangumiURL = bgm.BangumiURL
			}
		}
		attrib := e.resolver.Resolve(fctx, bangumi.AttributionRequest{
			CacheKey:         ck,
			FileName:         mctx.fileName,
			DandanAnimeTitle: dTitle,
			DandanAnimeID:    dAnimeID,
			DandanBangumiURL: dBangumiURL,
			EpisodeHint:      mctx.epHint,
			SeasonHint:       mctx.seasonHint,
			Signals:          &sigCopy,
			FolderCacheKey:   mctx.folderCacheKey,
		})
		var th []bangumi.EpisodeCommentThread
		var lerr string
		if attrib.EpisodeID != nil && *attrib.EpisodeID > 0 {
			loaded, err := e.comments.GetEpisodeComments(fctx, *attrib.EpisodeID)
			if err != nil {
				lerr = err.Error()
			} else {
				th = loaded
			}
		}
		if fctx.Err() != nil {
			return
		}
		e.sendAsync(fctx, asyncMsg{
			gen: gen,
			fn: func() {
				if e.cacheKey == path {
					e.cacheKey = ck
				}
				if e.manualAttrEpoch != attrEpoch {
					return
				}
				e.applyAttributionState(attrib, th, lerr, false, nil)
				e.commentsState.SelectedIdx = 0
				if e.hudMode == osd.HUDComments {
					e.renderHUD(ctx)
				}
			},
		})
	}()
}

func (e *Engine) loadReviewsAsync(ctx context.Context) {
	if e.commentsState.SubjectID == nil || *e.commentsState.SubjectID <= 0 {
		return
	}
	sid := *e.commentsState.SubjectID
	gen := e.fileGen
	fctx := e.activeFileCtx(ctx)
	e.commentsState.Loading = true
	e.renderHUD(ctx)
	go func() {
		revs, total, err := e.comments.GetSubjectReviews(fctx, sid, 20, 0)
		if fctx.Err() != nil {
			return
		}
		e.sendAsync(fctx, asyncMsg{
			gen: gen,
			fn: func() {
				e.commentsState.Loading = false
				if err != nil {
					e.commentsState.ErrorText = err.Error()
				} else {
					e.commentsState.Reviews = revs
					e.commentsState.ReviewTotal = total
					e.commentsState.SelectedIdx = 0
				}
				if e.hudMode == osd.HUDComments {
					e.renderHUD(ctx)
				}
			},
		})
	}()
}
