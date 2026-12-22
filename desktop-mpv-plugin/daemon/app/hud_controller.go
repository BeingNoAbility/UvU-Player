package app

import (
	"context"
	"encoding/json"
	"fmt"
	"strconv"
	"strings"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/bangumi"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/config"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/danmaku"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/extract"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/match"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/osd"
)

func (e *Engine) handleUserCmd(ctx context.Context, raw json.RawMessage) {
	var rawStr string
	if json.Unmarshal(raw, &rawStr) != nil || strings.TrimSpace(rawStr) == "" {
		return
	}
	var payload struct {
		Seq int64  `json:"seq"`
		Cmd string `json:"cmd"`
		Arg string `json:"arg"`
	}
	if json.Unmarshal([]byte(rawStr), &payload) == nil && payload.Cmd != "" {
		if payload.Seq > 0 && payload.Seq <= e.lastCmdSeq {
			return
		}
		if payload.Seq > 0 {
			e.lastCmdSeq = payload.Seq
		}
		e.dispatchCommand(ctx, payload.Cmd, payload.Arg)
		return
	}
	e.dispatchCommand(ctx, strings.TrimSpace(rawStr), "")
}

func (e *Engine) dispatchCommand(ctx context.Context, cmd, arg string) {
	switch cmd {
	case "toggle_danmaku":
		e.cfg.DanmakuEnabled = !e.cfg.DanmakuEnabled
		e.refreshRenderMode(ctx)
		if e.cfg.DanmakuEnabled {
			e.showToast(ctx, "弹幕已开启")
		} else {
			e.showToast(ctx, "弹幕已关闭")
		}
	case "offset_minus":
		e.sessionOffsetSec = config.ClampOffsetSec(e.sessionOffsetSec - 0.5)
		e.assDirty = true
		e.refreshRenderMode(ctx)
		e.showToast(ctx, fmt.Sprintf("弹幕时间偏移: %+.1fs", e.sessionOffsetSec))
	case "offset_plus":
		e.sessionOffsetSec = config.ClampOffsetSec(e.sessionOffsetSec + 0.5)
		e.assDirty = true
		e.refreshRenderMode(ctx)
		e.showToast(ctx, fmt.Sprintf("弹幕时间偏移: %+.1fs", e.sessionOffsetSec))
	case "toggle_comments":
		if e.hudMode == osd.HUDComments {
			e.closeHUD(ctx)
		} else {
			e.openCommentsHUD(ctx)
		}
	case "toggle_manual":
		if e.hudMode == osd.HUDManualMatch {
			e.closeHUD(ctx)
		} else {
			e.openManualHUD(ctx)
		}
	case "close_hud", "esc":
		if e.hudMode == osd.HUDComments && e.commentsState.SelectedReview != nil {
			e.commentsState.SelectedReview = nil
			e.commentsState.DetailScroll = 0
			e.renderHUD(ctx)
			break
		}
		if e.hudMode == osd.HUDManualMatch && e.searchState.PickingEpisodes {
			e.manualBackToAnimeList(ctx)
			break
		}
		e.closeHUD(ctx)
	case "bs":
		if e.hudMode == osd.HUDComments && e.commentsState.SelectedReview != nil {
			e.commentsState.SelectedReview = nil
			e.commentsState.DetailScroll = 0
			e.renderHUD(ctx)
			break
		}
		if e.hudMode == osd.HUDManualMatch && e.searchState.PickingEpisodes {
			e.manualBackToAnimeList(ctx)
			break
		}
	case "up", "down", "left", "right", "pgup", "pgdwn", "enter", "tab", "spoiler", "refresh", "prompt":
		e.routeHUDAction(ctx, cmd, arg)
	case "digit_1", "digit_2", "digit_3", "digit_4", "digit_5", "digit_6", "digit_7", "digit_8":
		idx, _ := strconv.Atoi(strings.TrimPrefix(cmd, "digit_"))
		if e.hudMode == osd.HUDManualMatch && idx >= 1 && idx <= len(e.searchState.Candidates) {
			e.searchState.SelectedIdx = idx - 1
			e.confirmManualSelection(ctx)
		} else if e.hudMode == osd.HUDComments {
			if idx == 1 {
				e.commentsState.Tab = osd.TabEpisodeComments
				e.commentsState.SelectedReview = nil
				e.commentsState.SelectedIdx = 0
				e.renderHUD(ctx)
			} else if idx == 2 {
				e.switchCommentsToReviews(ctx)
			}
		}
	}
	e.syncDebugState(ctx, true)
}

func (e *Engine) setHudMode(ctx context.Context, mode osd.HUDMode) {
	e.hudMode = mode
	if string(mode) != e.lastHudModeStr {
		e.lastHudModeStr = string(mode)
		_ = e.ipc.SetProperty(ctx, "user-data/uvu-hud-mode", string(mode))
	}
}

func (e *Engine) closeHUD(ctx context.Context) {
	e.setHudMode(ctx, osd.HUDNone)
	_ = e.ipc.RemoveOSDOverlay(ctx, osd.OverlayIDHud)
}

func (e *Engine) renderHUD(ctx context.Context) {
	switch e.hudMode {
	case osd.HUDComments:
		r := osd.RenderCommentsHUD(e.commentsState)
		_ = e.ipc.ShowOSDOverlay(ctx, osd.OverlayIDHud, r.Data, danmaku.CanonicalPlayResX, danmaku.CanonicalPlayResY)
	case osd.HUDManualMatch:
		r := osd.RenderManualSearchHUD(e.searchState)
		_ = e.ipc.ShowOSDOverlay(ctx, osd.OverlayIDHud, r.Data, danmaku.CanonicalPlayResX, danmaku.CanonicalPlayResY)
	default:
		_ = e.ipc.RemoveOSDOverlay(ctx, osd.OverlayIDHud)
	}
}

func (e *Engine) openCommentsHUD(ctx context.Context) {
	e.setHudMode(ctx, osd.HUDComments)
	e.renderHUD(ctx)
	if e.commentsState.SubjectID == nil && !e.commentsState.Loading {
		e.reloadCommentsAttribution(ctx)
	} else if e.commentsState.Tab == osd.TabSubjectReviews && len(e.commentsState.Reviews) == 0 {
		e.loadReviewsAsync(ctx)
	}
}

func (e *Engine) switchCommentsToReviews(ctx context.Context) {
	e.commentsState.Tab = osd.TabSubjectReviews
	e.commentsState.SelectedReview = nil
	e.commentsState.SelectedIdx = 0
	if len(e.commentsState.Reviews) == 0 && e.commentsState.SubjectID != nil && *e.commentsState.SubjectID > 0 {
		e.loadReviewsAsync(ctx)
	}
	e.renderHUD(ctx)
}

func (e *Engine) activeManualBacking() []osd.SearchCandidate {
	if e.searchState.PickingEpisodes {
		return e.searchState.AllEpisodes
	}
	return e.searchState.AllCandidates
}

func (e *Engine) manualTotalPages() int {
	n := len(e.activeManualBacking())
	if n == 0 {
		return 1
	}
	return (n + osd.ManualCandidatesPerPage - 1) / osd.ManualCandidatesPerPage
}

func (e *Engine) syncManualSearchPage() {
	backing := e.activeManualBacking()
	totalPages := e.manualTotalPages()
	if e.searchState.Page < 0 {
		e.searchState.Page = 0
	}
	if e.searchState.Page >= totalPages {
		e.searchState.Page = totalPages - 1
	}
	start := e.searchState.Page * osd.ManualCandidatesPerPage
	if start > len(backing) {
		start = len(backing)
	}
	end := start + osd.ManualCandidatesPerPage
	if end > len(backing) {
		end = len(backing)
	}
	e.searchState.Candidates = backing[start:end]
	if len(e.searchState.Candidates) == 0 {
		e.searchState.SelectedIdx = 0
	} else if e.searchState.SelectedIdx < 0 {
		e.searchState.SelectedIdx = 0
	} else if e.searchState.SelectedIdx >= len(e.searchState.Candidates) {
		e.searchState.SelectedIdx = len(e.searchState.Candidates) - 1
	}
}

func (e *Engine) manualBackToAnimeList(ctx context.Context) {
	e.searchState.PickingEpisodes = false
	e.searchState.Page = e.searchState.SavedAnimePage
	e.searchState.SelectedIdx = e.searchState.SavedAnimeIdx
	e.syncManualSearchPage()
	e.renderHUD(ctx)
}

func (e *Engine) syncSearchKeywordProp(ctx context.Context) {
	_ = e.ipc.SetProperty(ctx, "user-data/uvu-search-kw", e.searchState.Keyword)
}

func (e *Engine) openManualHUD(ctx context.Context) {
	e.setHudMode(ctx, osd.HUDManualMatch)
	if strings.TrimSpace(e.searchState.Keyword) == "" {
		mctx := buildMediaPipelineContext(e.currentPath)
		if len(mctx.signals.QueryCandidates) > 0 {
			e.searchState.Keyword = mctx.signals.QueryCandidates[0]
		} else {
			e.searchState.Keyword = extract.CleanSearchKeyword(mctx.fileName)
		}
	}
	e.syncSearchKeywordProp(ctx)
	e.searchState.PickingEpisodes = false
	e.searchState.Page = 0
	e.searchState.SelectedIdx = 0
	e.renderHUD(ctx)
	e.runManualSearch(ctx)
}

func (e *Engine) runManualSearch(ctx context.Context) {
	kw := strings.TrimSpace(e.searchState.Keyword)
	if kw == "" {
		return
	}
	e.syncSearchKeywordProp(ctx)
	e.searchState.Loading = true
	e.searchState.ErrorText = ""
	e.searchState.PickingEpisodes = false
	e.searchState.AllEpisodes = nil
	e.searchState.Page = 0
	e.searchState.SelectedIdx = 0
	e.renderHUD(ctx)

	gen := e.fileGen
	e.searchEpoch++
	epoch := e.searchEpoch
	target := e.searchState.Target
	fctx := e.activeFileCtx(ctx)
	go func() {
		var cands []osd.SearchCandidate
		var serr string
		if target == osd.SearchTargetBangumi {
			var res []bangumi.Candidate
			var err error
			if sid, parseErr := strconv.ParseInt(kw, 10, 64); parseErr == nil && sid > 0 {
				var subj *bangumi.Candidate
				subj, err = e.catalog.GetSubject(fctx, sid)
				if err == nil && subj != nil {
					res = []bangumi.Candidate{*subj}
				}
			} else if extCat, ok := e.catalog.(bangumi.ExtendedCatalog); ok {
				res, err = extCat.SearchWithTypes(fctx, kw, 20, []int{2, 6})
			} else {
				res, err = e.catalog.Search(fctx, kw, 20)
			}
			if err != nil {
				serr = err.Error()
			} else {
				for _, r := range res {
					sub := fmt.Sprintf("bgm#%d", r.SubjectID)
					if r.Date != nil {
						sub += " · " + *r.Date
					}
					cands = append(cands, osd.SearchCandidate{ID: r.SubjectID, Title: r.Title, Subtitle: sub})
				}
			}
		} else {
			res, err := e.dandan.SearchAnime(fctx, kw)
			if err != nil {
				serr = err.Error()
			} else {
				for _, a := range res {
					cands = append(cands, osd.SearchCandidate{ID: a.AnimeID, Title: a.AnimeTitle, Subtitle: a.Type})
				}
			}
		}
		if fctx.Err() != nil {
			return
		}
		e.sendAsync(fctx, asyncMsg{
			gen: gen,
			fn: func() {
				if e.searchEpoch != epoch {
					return
				}
				e.searchState.Loading = false
				e.searchState.ErrorText = serr
				e.searchState.AllCandidates = cands
				e.searchState.Page = 0
				e.searchState.SelectedIdx = 0
				e.syncManualSearchPage()
				if e.hudMode == osd.HUDManualMatch {
					e.renderHUD(ctx)
				}
			},
		})
	}()
}

func (e *Engine) routeHUDAction(ctx context.Context, cmd, arg string) {
	switch e.hudMode {
	case osd.HUDComments:
		switch cmd {
		case "up":
			if e.commentsState.SelectedReview != nil {
				if e.commentsState.DetailScroll > 0 {
					e.commentsState.DetailScroll--
				}
			} else if e.commentsState.SelectedIdx > 0 {
				e.commentsState.SelectedIdx--
			}
		case "down":
			if e.commentsState.SelectedReview != nil {
				maxScroll := osd.MaxReviewDetailScroll(e.commentsState)
				if e.commentsState.DetailScroll < maxScroll {
					e.commentsState.DetailScroll++
				}
			} else {
				maxLen := len(e.commentsState.Threads)
				if e.commentsState.Tab == osd.TabSubjectReviews {
					maxLen = len(e.commentsState.Reviews)
				}
				if e.commentsState.SelectedIdx+1 < maxLen {
					e.commentsState.SelectedIdx++
				}
			}
		case "pgup":
			if e.commentsState.SelectedReview != nil {
				e.commentsState.DetailScroll -= 12
				if e.commentsState.DetailScroll < 0 {
					e.commentsState.DetailScroll = 0
				}
			} else {
				e.commentsState.SelectedIdx -= 6
				if e.commentsState.SelectedIdx < 0 {
					e.commentsState.SelectedIdx = 0
				}
			}
		case "pgdwn":
			if e.commentsState.SelectedReview != nil {
				maxScroll := osd.MaxReviewDetailScroll(e.commentsState)
				e.commentsState.DetailScroll += 12
				if e.commentsState.DetailScroll > maxScroll {
					e.commentsState.DetailScroll = maxScroll
				}
			} else {
				maxLen := len(e.commentsState.Threads)
				if e.commentsState.Tab == osd.TabSubjectReviews {
					maxLen = len(e.commentsState.Reviews)
				}
				if maxLen > 0 {
					e.commentsState.SelectedIdx += 6
					if e.commentsState.SelectedIdx >= maxLen {
						e.commentsState.SelectedIdx = maxLen - 1
					}
				}
			}
		case "left":
			if e.commentsState.SelectedReview != nil {
				e.commentsState.SelectedReview = nil
				e.commentsState.DetailScroll = 0
			} else if e.commentsState.Tab == osd.TabSubjectReviews {
				e.commentsState.Tab = osd.TabEpisodeComments
				e.commentsState.SelectedIdx = 0
			}
		case "right":
			if e.commentsState.Tab == osd.TabEpisodeComments {
				e.switchCommentsToReviews(ctx)
				return
			}
		case "tab":
			if e.commentsState.Tab == osd.TabEpisodeComments {
				e.switchCommentsToReviews(ctx)
				return
			} else if e.commentsState.SelectedReview == nil {
				e.commentsState.Tab = osd.TabEpisodeComments
				e.commentsState.SelectedIdx = 0
			}
		case "enter":
			if e.commentsState.Tab == osd.TabEpisodeComments {
				if e.commentsState.SelectedIdx >= 0 && e.commentsState.SelectedIdx < len(e.commentsState.Threads) {
					tid := e.commentsState.Threads[e.commentsState.SelectedIdx].ID
					if e.commentsState.ExpandedThreadID == tid {
						e.commentsState.ExpandedThreadID = 0
					} else {
						e.commentsState.ExpandedThreadID = tid
					}
				}
			} else if e.commentsState.SelectedReview == nil && e.commentsState.SelectedIdx < len(e.commentsState.Reviews) {
				blogID := e.commentsState.Reviews[e.commentsState.SelectedIdx].BlogID
				e.commentsState.Loading = true
				gen := e.fileGen
				fctx := e.activeFileCtx(ctx)
				go func() {
					detail, err := e.comments.GetReviewDetail(fctx, blogID)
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
								e.commentsState.SelectedReview = detail
								e.commentsState.DetailScroll = 0
							}
							if e.hudMode == osd.HUDComments {
								e.renderHUD(ctx)
							}
						},
					})
				}()
			}
		case "spoiler":
			e.commentsState.SpoilerRevealed = !e.commentsState.SpoilerRevealed
		case "refresh":
			e.reloadCommentsAttribution(ctx)
			return
		}
		e.renderHUD(ctx)

	case osd.HUDManualMatch:
		switch cmd {
		case "up":
			if e.searchState.SelectedIdx > 0 {
				e.searchState.SelectedIdx--
			} else if e.searchState.Page > 0 {
				e.searchState.Page--
				e.syncManualSearchPage()
				if len(e.searchState.Candidates) > 0 {
					e.searchState.SelectedIdx = len(e.searchState.Candidates) - 1
				}
			}
		case "down":
			if e.searchState.SelectedIdx+1 < len(e.searchState.Candidates) {
				e.searchState.SelectedIdx++
			} else if e.searchState.Page+1 < e.manualTotalPages() {
				e.searchState.Page++
				e.searchState.SelectedIdx = 0
				e.syncManualSearchPage()
			}
		case "left", "pgup":
			if e.searchState.Page > 0 {
				e.searchState.Page--
				e.searchState.SelectedIdx = 0
				e.syncManualSearchPage()
			}
		case "right", "pgdwn":
			if e.searchState.Page+1 < e.manualTotalPages() {
				e.searchState.Page++
				e.searchState.SelectedIdx = 0
				e.syncManualSearchPage()
			}
		case "tab":
			if !e.searchState.PickingEpisodes {
				e.toggleSearchTarget(ctx)
				return
			}
		case "enter":
			e.confirmManualSelection(ctx)
			return
		case "prompt":
			if strings.TrimSpace(arg) != "" {
				e.searchState.Keyword = strings.TrimSpace(arg)
				e.syncSearchKeywordProp(ctx)
				e.runManualSearch(ctx)
				return
			}
			e.launchCustomPrompt(ctx)
			return
		}
		e.renderHUD(ctx)
	}
}

func (e *Engine) toggleSearchTarget(ctx context.Context) {
	if e.searchState.Target == osd.SearchTargetDanmaku {
		e.searchState.Target = osd.SearchTargetBangumi
	} else {
		e.searchState.Target = osd.SearchTargetDanmaku
	}
	e.runManualSearch(ctx)
}

func (e *Engine) launchCustomPrompt(ctx context.Context) {
	if e.searchState.PromptActive {
		return
	}
	e.searchState.PromptActive = true
	gen := e.fileGen
	initial := e.searchState.Keyword
	cmdOverride := e.cfg.CustomPromptCommand
	fctx := e.activeFileCtx(ctx)
	go func() {
		kw, err := osd.PromptCustomKeyword(fctx, initial, cmdOverride)
		if fctx.Err() != nil {
			return
		}
		e.sendAsync(fctx, asyncMsg{
			gen: gen,
			fn: func() {
				e.searchState.PromptActive = false
				if err != nil {
					e.showToast(ctx, "关键词输入框已取消或不可用")
					return
				}
				if kw != "" {
					e.searchState.Keyword = kw
					e.runManualSearch(ctx)
				}
			},
		})
	}()
}

func (e *Engine) confirmManualSelection(ctx context.Context) {
	if e.searchState.SelectedIdx < 0 || e.searchState.SelectedIdx >= len(e.searchState.Candidates) {
		return
	}
	picked := e.searchState.Candidates[e.searchState.SelectedIdx]
	gen := e.fileGen
	mediaPath := e.currentPath
	ck := e.cacheKey
	fctx := e.activeFileCtx(ctx)
	e.searchEpoch++

	if e.searchState.Target == osd.SearchTargetBangumi {
		subjectID := picked.ID
		e.manualAttrEpoch++
		attrEpoch := e.manualAttrEpoch
		e.closeHUD(ctx)
		e.commentsState.Loading = true
		go func() {
			if ck == mediaPath && mediaPath != "" {
				ck, _, _ = stableCacheKeyForPath(mediaPath)
			}
			mctx := buildMediaPipelineContext(mediaPath)
			sigCopy := mctx.signals
			attrib := e.resolver.Resolve(fctx, bangumi.AttributionRequest{
				CacheKey:        ck,
				FileName:        mctx.fileName,
				EpisodeHint:     mctx.epHint,
				SeasonHint:      mctx.seasonHint,
				ManualSubjectID: &subjectID,
				Signals:         &sigCopy,
				FolderCacheKey:  mctx.folderCacheKey,
			})
			var th []bangumi.EpisodeCommentThread
			var lerr string
			if attrib.EpisodeID != nil && *attrib.EpisodeID > 0 {
				var err error
				th, err = e.comments.GetEpisodeComments(fctx, *attrib.EpisodeID)
				if err != nil {
					lerr = err.Error()
				}
			}
			if fctx.Err() != nil {
				return
			}
			e.sendAsync(fctx, asyncMsg{
				gen: gen,
				fn: func() {
					if e.cacheKey == mediaPath {
						e.cacheKey = ck
					}
					if e.manualAttrEpoch != attrEpoch {
						return
					}
					noConflict := false
					e.applyAttributionState(attrib, th, lerr, true, &noConflict)
					e.openCommentsHUD(ctx)
					e.showToast(ctx, "已绑定 Bangumi: "+picked.Title)

					// Bidirectional linkage (Bangumi -> Dandanplay): rescue danmaku if not locked by MANUAL/BILI_XML/HASH
					if e.matchMethod != "MANUAL" && e.matchMethod != "BILI_XML" && e.matchMethod != "HASH" {
						e.manualDanmakuEpoch++
						dmEpoch := e.manualDanmakuEpoch
						go func(targetSubjID int64, targetTitle string) {
							animes, aerr := e.dandan.SearchAnime(fctx, targetTitle)
							if aerr != nil || len(animes) == 0 || fctx.Err() != nil {
								return
							}
							var pickedAnimeID int64
							for _, a := range animes {
								if bid, perr := strconv.ParseInt(strings.TrimSpace(a.BangumiID), 10, 64); perr == nil && bid == targetSubjID {
									if pickedAnimeID == 0 {
										pickedAnimeID = a.AnimeID
									} else {
										pickedAnimeID = -1
										break
									}
								}
							}
							if pickedAnimeID <= 0 {
								conv := make([]match.Anime, len(animes))
								for i, a := range animes {
									conv[i] = match.Anime{AnimeID: a.AnimeID, AnimeTitle: a.AnimeTitle, Type: a.Type}
								}
								if sel := match.SelectAnimeForFileNameSearchDetailed(conv, mctx.seasonHint, mctx.signals.ArcSubtitle, mctx.signals.MediaFormHint, targetTitle, mctx.signals.PartHint); sel != nil {
									pickedAnimeID = sel.Anime.AnimeID
								}
							}
							if pickedAnimeID <= 0 {
								return
							}
							bgmAnime, berr := e.dandan.Bangumi(fctx, pickedAnimeID)
							if berr != nil || bgmAnime == nil || fctx.Err() != nil {
								return
							}
							eps := make([]match.Episode, len(bgmAnime.Episodes))
							for i, ep := range bgmAnime.Episodes {
								num := ep.EpisodeNumber
								eps[i] = match.Episode{EpisodeID: ep.EpisodeID, EpisodeNumber: &num, EpisodeTitle: ep.EpisodeTitle}
							}
							loc := match.LocateEpisodeWithHints(eps, mctx.fileName, mctx.epHint, nil, 0, false, true, mctx.signals.SiblingMinEpisode, mctx.signals.IsSpecial, mctx.signals.SpecialIndex, mctx.signals.EpisodeDecimalHint)
							if loc == nil {
								return
							}
							dmEntries, cerr := e.dandan.Comments(fctx, loc.EpisodeID, true)
							if cerr != nil || len(dmEntries) == 0 || fctx.Err() != nil {
								return
							}
							e.sendAsync(fctx, asyncMsg{
								gen: gen,
								fn: func() {
									if e.manualDanmakuEpoch != dmEpoch {
										return
									}
									e.entries = dmEntries
									e.prepared = nil
									e.assDirty = true
									e.matchTitle = bgmAnime.AnimeTitle + " - " + loc.EpisodeTitle
									e.matchMethod = "BANGUMI_DATABASE"
									e.dandanAnimeTitle = bgmAnime.AnimeTitle
									e.dandanAnimeID = bgmAnime.AnimeID
									e.refreshRenderMode(ctx)
									e.showToast(ctx, fmt.Sprintf("已联动更新弹幕 (%d 条)", len(dmEntries)))
								},
							})
						}(subjectID, picked.Title)
					}
				},
			})
		}()
		return
	}

	// Danmaku episode picked directly
	if e.searchState.PickingEpisodes && picked.Episode != nil && e.searchState.PickedAnime != nil {
		ep := *picked.Episode
		animeTitle := e.searchState.PickedAnime.Title
		animeID := e.searchState.PickedAnime.ID
		e.manualDanmakuEpoch++
		dmEpoch := e.manualDanmakuEpoch
		e.closeHUD(ctx)
		go func() {
			if ck == mediaPath && mediaPath != "" {
				ck, _, _ = stableCacheKeyForPath(mediaPath)
			}
			c, err := e.dandan.Comments(fctx, ep.EpisodeID, true)
			if fctx.Err() != nil {
				return
			}
			if err == nil && e.cache != nil {
				e.cache.SaveManualDanmaku(ck, bangumi.ManualDanmakuEntry{
					EpisodeID:    ep.EpisodeID,
					AnimeID:      animeID,
					AnimeTitle:   animeTitle,
					EpisodeTitle: ep.EpisodeTitle,
					MatchMethod:  "MANUAL",
					Manual:       true,
				})
				mctx := buildMediaPipelineContext(mediaPath)
				pickedNum, _ := strconv.Atoi(strings.TrimSpace(ep.EpisodeNumber))
				localNum := 0
				if mctx.epHint != nil {
					localNum = *mctx.epHint
				}
				if bangumi.CanWriteFolderDanmakuBinding(mctx.folderCacheKey, &mctx.signals, pickedNum, localNum) {
					e.cache.SaveFolderDanmaku(mctx.folderCacheKey, bangumi.FolderDanmakuBinding{
						AnimeID:         animeID,
						AnimeTitle:      animeTitle,
						EpisodeOffset:   localNum - pickedNum,
						MediaForm:       string(mctx.signals.MediaFormHint),
						SampleFileTitle: extract.ParseMediaIdentitySignals(mctx.signals.FileName, "", nil).SeriesRoot,
						Manual:          true,
					}, 0)
				}
			}
			var linkedURL string
			autoBangumiCleared := false
			if err == nil {
				if bgm, berr := e.dandan.Bangumi(fctx, animeID); berr == nil && bgm != nil {
					linkedURL = bgm.BangumiURL
				}
				if e.cache != nil {
					mctx := buildMediaPipelineContext(mediaPath)
					epAuto := e.cache.ClearAttributionIfAuto(ck)
					folderAuto := e.cache.ClearFolderConsensusIfAuto(mctx.folderCacheKey)
					autoBangumiCleared = epAuto && folderAuto
				}
			}
			e.sendAsync(fctx, asyncMsg{
				gen: gen,
				fn: func() {
					if e.cacheKey == mediaPath {
						e.cacheKey = ck
					}
					if e.manualDanmakuEpoch != dmEpoch {
						return
					}
					if err != nil {
						e.showToast(ctx, "弹幕拉取失败: "+err.Error())
						return
					}
					e.entries = c
					e.prepared = nil
					e.assDirty = true
					e.matchTitle = animeTitle + " - " + ep.EpisodeTitle
					e.matchMethod = "MANUAL"
					e.dandanAnimeTitle = animeTitle
					e.dandanAnimeID = animeID
					if linkedURL != "" {
						e.dandanBangumiURL = linkedURL
					}
					if autoBangumiCleared {
						e.commentsState.SubjectID = nil
						e.commentsState.SubjectTitle = ""
						e.commentsState.EpisodeID = nil
						e.commentsState.EpisodeTitle = ""
						e.commentsState.EpisodeSort = nil
						e.commentsState.Threads = nil
						e.commentsState.Reviews = nil
						if e.hudMode == osd.HUDComments {
							e.reloadCommentsAttribution(ctx)
						}
					}
					e.refreshRenderMode(ctx)
					e.showToast(ctx, fmt.Sprintf("手动切换弹幕成功 (%d 条)", len(c)))
				},
			})
		}()
		return
	}

	// Danmaku anime picked -> try auto locate episode; if missing, present ALL episodes with pagination
	e.searchState.Loading = true
	e.renderHUD(ctx)
	e.manualDanmakuEpoch++
	dmEpoch := e.manualDanmakuEpoch
	searchEpoch := e.searchEpoch
	go func() {
		if ck == mediaPath && mediaPath != "" {
			ck, _, _ = stableCacheKeyForPath(mediaPath)
		}
		bgmAnime, err := e.dandan.Bangumi(fctx, picked.ID)
		if fctx.Err() != nil {
			return
		}
		if err != nil || bgmAnime == nil {
			e.sendAsync(fctx, asyncMsg{
				gen: gen,
				fn: func() {
					if e.manualDanmakuEpoch != dmEpoch || e.searchEpoch != searchEpoch || e.hudMode != osd.HUDManualMatch {
						return
					}
					e.searchState.Loading = false
					e.searchState.ErrorText = "获取分集失败"
					e.renderHUD(ctx)
				},
			})
			return
		}
		eps := make([]match.Episode, len(bgmAnime.Episodes))
		for i, ep := range bgmAnime.Episodes {
			num := ep.EpisodeNumber
			eps[i] = match.Episode{EpisodeID: ep.EpisodeID, EpisodeNumber: &num, EpisodeTitle: ep.EpisodeTitle}
		}
		mctx := buildMediaPipelineContext(mediaPath)
		located := match.LocateEpisodeWithHints(eps, mctx.fileName, mctx.epHint, nil, 0, false, true, mctx.signals.SiblingMinEpisode, mctx.signals.IsSpecial, mctx.signals.SpecialIndex, mctx.signals.EpisodeDecimalHint)
		if located != nil {
			c, cerr := e.dandan.Comments(fctx, located.EpisodeID, true)
			if fctx.Err() != nil {
				return
			}
			autoBangumiCleared := false
			if cerr == nil && e.cache != nil {
				e.cache.SaveManualDanmaku(ck, bangumi.ManualDanmakuEntry{
					EpisodeID:    located.EpisodeID,
					AnimeID:      bgmAnime.AnimeID,
					AnimeTitle:   bgmAnime.AnimeTitle,
					EpisodeTitle: located.EpisodeTitle,
					MatchMethod:  "MANUAL",
					Manual:       true,
				})
				pickedNum := 0
				if located.EpisodeNumber != nil {
					pickedNum, _ = strconv.Atoi(strings.TrimSpace(*located.EpisodeNumber))
				}
				localNum := 0
				if mctx.epHint != nil {
					localNum = *mctx.epHint
				}
				if bangumi.CanWriteFolderDanmakuBinding(mctx.folderCacheKey, &mctx.signals, pickedNum, localNum) {
					e.cache.SaveFolderDanmaku(mctx.folderCacheKey, bangumi.FolderDanmakuBinding{
						AnimeID:         bgmAnime.AnimeID,
						AnimeTitle:      bgmAnime.AnimeTitle,
						EpisodeOffset:   localNum - pickedNum,
						MediaForm:       string(mctx.signals.MediaFormHint),
						SampleFileTitle: extract.ParseMediaIdentitySignals(mctx.signals.FileName, "", nil).SeriesRoot,
						Manual:          true,
					}, 0)
				}
				epAuto := e.cache.ClearAttributionIfAuto(ck)
				folderAuto := e.cache.ClearFolderConsensusIfAuto(mctx.folderCacheKey)
				autoBangumiCleared = epAuto && folderAuto
			}
			e.sendAsync(fctx, asyncMsg{
				gen: gen,
				fn: func() {
					if e.cacheKey == mediaPath {
						e.cacheKey = ck
					}
					if e.manualDanmakuEpoch != dmEpoch {
						return
					}
					e.searchState.Loading = false
					if cerr != nil {
						e.showToast(ctx, "弹幕拉取失败: "+cerr.Error())
						return
					}
					e.closeHUD(ctx)
					e.entries = c
					e.prepared = nil
					e.assDirty = true
					e.matchTitle = bgmAnime.AnimeTitle + " - " + located.EpisodeTitle
					e.matchMethod = "MANUAL"
					e.dandanAnimeTitle = bgmAnime.AnimeTitle
					e.dandanAnimeID = bgmAnime.AnimeID
					if bgmAnime.BangumiURL != "" {
						e.dandanBangumiURL = bgmAnime.BangumiURL
					}
					if autoBangumiCleared {
						e.commentsState.SubjectID = nil
						e.commentsState.SubjectTitle = ""
						e.commentsState.EpisodeID = nil
						e.commentsState.EpisodeTitle = ""
						e.commentsState.EpisodeSort = nil
						e.commentsState.Threads = nil
						e.commentsState.Reviews = nil
					}
					e.refreshRenderMode(ctx)
					e.showToast(ctx, fmt.Sprintf("手动匹配成功 (%d 条弹幕)", len(c)))
				},
			})
			return
		}

		// Present ALL episodes with full pagination (eliminating 8-episode truncation)
		epCands := make([]osd.SearchCandidate, 0, len(bgmAnime.Episodes))
		for i := range bgmAnime.Episodes {
			ep := bgmAnime.Episodes[i]
			epCopy := ep
			epCands = append(epCands, osd.SearchCandidate{
				ID:      ep.EpisodeID,
				Title:   fmt.Sprintf("第%s话 %s", ep.EpisodeNumber, ep.EpisodeTitle),
				Episode: &epCopy,
			})
		}
		if fctx.Err() != nil {
			return
		}
		e.sendAsync(fctx, asyncMsg{
			gen: gen,
			fn: func() {
				if e.manualDanmakuEpoch != dmEpoch || e.searchEpoch != searchEpoch || e.hudMode != osd.HUDManualMatch {
					return
				}
				e.searchState.Loading = false
				e.searchState.SavedAnimePage = e.searchState.Page
				e.searchState.SavedAnimeIdx = e.searchState.SelectedIdx
				e.searchState.PickingEpisodes = true
				pickedCopy := picked
				e.searchState.PickedAnime = &pickedCopy
				e.searchState.AllEpisodes = epCands
				e.searchState.Page = 0
				e.searchState.SelectedIdx = 0
				e.syncManualSearchPage()
				e.renderHUD(ctx)
			},
		})
	}()
}
