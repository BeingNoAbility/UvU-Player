package app

import (
	"context"
	"encoding/json"
	"fmt"
	"net/url"
	"os"
	stdpath "path"
	"path/filepath"
	"strings"
	"time"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/bangumi"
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
	if epHint == nil {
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
	e.cancelActiveFile()
	e.fileGen++
	gen := e.fileGen

	if e.danmakuSid > 0 {
		_, _ = e.ipc.Command(ctx, []any{"sub-remove", e.danmakuSid})
		e.danmakuSid = 0
		_ = e.ipc.SetProperty(ctx, "user-data/uvu-danmaku-sid", 0)
	}
	e.cleanupTempAss()
	_ = e.ipc.RemoveOSDOverlay(ctx, osd.OverlayIDDanmaku)

	// Re-sync track-list and sid on fresh file
	e.hasKnownTrackList = false
	e.tracks = nil
	if raw, err := e.ipc.GetPropertyRaw(ctx, "sid"); err == nil {
		e.applySid(raw)
	}
	if raw, err := e.ipc.GetPropertyRaw(ctx, "track-list"); err == nil {
		e.applyTrackList(ctx, raw)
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
	e.matchTitle = ""
	e.matchMethod = ""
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
	cacheKey, fileSize, fileHash := stableCacheKeyForPath(mediaPath)

	var entries []dandan.CommentEntry
	var matchTitle string
	var matchMethod string
	var dandanTitle string
	var dandanAnimeID int64
	var dandanBangumiURL string
	epHint := mctx.epHint
	seasonHint := mctx.seasonHint

	// 1) Local Bili XML sidecar check
	if e.cfg.LocalBiliXmlSidecar {
		if sidecar := dandan.FindSidecarXML(mediaPath); sidecar != "" {
			if raw, err := os.ReadFile(sidecar); err == nil {
				entries = dandan.ParseBiliXML(string(raw))
				matchTitle = filepath.Base(sidecar)
				matchMethod = "BILI_XML"
			}
		}
	}

	// 2) Persisted manual danmaku selection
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
				matchMethod = "MANUAL"
			}
		}
	}

	// 3) Dandanplay v2 Hash match
	if len(entries) == 0 && fileHash != "" {
		if mr, err := e.dandan.Match(ctx, fileName, fileHash, fileSize); err == nil && mr.IsMatched && len(mr.Matches) > 0 {
			best := mr.Matches[0]
			if c, cerr := e.dandan.Comments(ctx, best.EpisodeID, true); cerr == nil {
				entries = c
				matchTitle = best.AnimeTitle + " - " + best.EpisodeTitle
				dandanTitle = best.AnimeTitle
				dandanAnimeID = best.AnimeID
				matchMethod = "HASH"
			}
		}
	}

	searchDandanByKeywords := func(keywords []string) {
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
			chosenAnime := match.SelectAnimeForFileNameSearchWithHints(converted, seasonHint, signals.ArcSubtitle, signals.MediaFormHint)
			if chosenAnime == nil {
				continue
			}
			bgmAnime, err := e.dandan.Bangumi(ctx, chosenAnime.AnimeID)
			if err != nil || bgmAnime == nil {
				continue
			}
			eps := make([]match.Episode, len(bgmAnime.Episodes))
			for i, ep := range bgmAnime.Episodes {
				num := ep.EpisodeNumber
				eps[i] = match.Episode{EpisodeID: ep.EpisodeID, EpisodeNumber: &num, EpisodeTitle: ep.EpisodeTitle}
			}
			if located := match.LocateEpisodeWithSibling(eps, fileName, epHint, nil, 0, false, true, signals.SiblingMinEpisode); located != nil {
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
		searchDandanByKeywords(kws)
	}

	// Fetch bangumiUrl when hash/manual matched dandanAnimeID
	if dandanAnimeID > 0 && dandanBangumiURL == "" {
		if bgmAnime, err := e.dandan.Bangumi(ctx, dandanAnimeID); err == nil && bgmAnime != nil {
			dandanBangumiURL = bgmAnime.BangumiURL
		}
	}

	if ctx.Err() != nil {
		return
	}

	// Push Danmaku immediately to main loop
	if len(entries) > 0 {
		e.sendAsync(ctx, asyncMsg{
			gen: gen,
			fn: func() {
				e.cacheKey = cacheKey
				if e.manualDanmakuEpoch != startDmEpoch {
					return
				}
				e.entries = entries
				e.prepared = nil
				e.assDirty = true
				e.matchTitle = matchTitle
				e.matchMethod = matchMethod
				e.refreshRenderMode(runCtx)
				e.showToast(runCtx, fmt.Sprintf("已加载弹幕 %d 条 (%s)", len(entries), matchMethod))
			},
		})
	}

	// 5) Standalone Bangumi attribution & initial episode comments preload
	if e.cfg.BangumiCommentsEnabled {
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

		// Reverse rescue: Bangumi official title -> Dandanplay when initial Dandanplay missed
		if len(entries) == 0 && attrib.SubjectID != nil && !attrib.Conflict && strings.TrimSpace(attrib.SubjectTitle) != "" {
			searchDandanByKeywords([]string{attrib.SubjectTitle})
			if len(entries) > 0 {
				e.sendAsync(ctx, asyncMsg{
					gen: gen,
					fn: func() {
						e.cacheKey = cacheKey
						if e.manualDanmakuEpoch != startDmEpoch {
							return
						}
						e.entries = entries
						e.prepared = nil
						e.assDirty = true
						e.matchTitle = matchTitle
						e.matchMethod = matchMethod
						e.refreshRenderMode(runCtx)
						e.showToast(runCtx, fmt.Sprintf("已加载弹幕 %d 条 (%s)", len(entries), matchMethod))
					},
				})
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
}

func (e *Engine) reloadCommentsAttribution(ctx context.Context) {
	e.commentsState.Loading = true
	e.commentsState.ErrorText = ""
	e.renderHUD(ctx)
	gen := e.fileGen
	attrEpoch := e.manualAttrEpoch
	path := e.currentPath
	ck := e.cacheKey
	title := e.matchTitle
	fctx := e.activeFileCtx(ctx)
	go func() {
		if ck == path && path != "" {
			ck, _, _ = stableCacheKeyForPath(path)
		}
		mctx := buildMediaPipelineContext(path)
		sigCopy := mctx.signals
		attrib := e.resolver.Resolve(fctx, bangumi.AttributionRequest{
			CacheKey:         ck,
			FileName:         mctx.fileName,
			DandanAnimeTitle: strings.Split(title, " - ")[0],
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
