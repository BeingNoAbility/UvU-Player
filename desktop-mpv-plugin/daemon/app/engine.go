package app

import (
	"context"
	"os"
	"sync/atomic"
	"time"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/bangumi"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/config"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/dandan"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/danmaku"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/ipc"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/osd"
)

type RenderMode string

const (
	RenderModeDisabled RenderMode = "disabled"
	RenderModeSubAdd   RenderMode = "sub-add"
	RenderModeOSDPos   RenderMode = "osd-pos"
)

type TrackItem struct {
	ID               int64  `json:"id"`
	Type             string `json:"type"`
	Selected         bool   `json:"selected"`
	External         bool   `json:"external"`
	ExternalFilename string `json:"external-filename"`
	Title            string `json:"title"`
}

type OSDDimensions struct {
	W int `json:"w"`
	H int `json:"h"`
}

type DebugSnapshot struct {
	PID                 int      `json:"pid"`
	Path                string   `json:"path"`
	RenderMode          string   `json:"renderMode"`
	PrimarySid          string   `json:"primarySid"`
	DanmakuSid          int64    `json:"danmakuSid"`
	DanmakuEnabled      bool     `json:"danmakuEnabled"`
	DanmakuCount        int      `json:"danmakuCount"`
	VisibleDanmakuCount int      `json:"visibleDanmakuCount"`
	OSDWidth            int      `json:"osdWidth"`
	OSDHeight           int      `json:"osdHeight"`
	Paused              bool     `json:"paused"`
	TimePos             float64  `json:"timePos"`
	OffsetSec           float64  `json:"offsetSec"`
	MatchTitle          string   `json:"matchTitle"`
	MatchMethod         string   `json:"matchMethod"`
	BangumiSubjectID    int64    `json:"bangumiSubjectId"`
	BangumiEpisodeID    int64    `json:"bangumiEpisodeId"`
	BangumiConflict     bool     `json:"bangumiConflict"`
	HUDMode             string   `json:"hudMode"`
	HUDTab              string   `json:"hudTab"`
	HUDPage             int      `json:"hudPage"`
	HUDTotalItems       int      `json:"hudTotalItems"`
	HUDSelectedIdx      int      `json:"hudSelectedIdx"`
	HUDSpoilerRevealed  bool     `json:"hudSpoilerRevealed"`
	HUDVisibleLines     []string `json:"hudVisibleLines"`
	CandidateCount      int      `json:"candidateCount"`
	CustomPromptActive  bool     `json:"customPromptActive"`
	LastTickSeq         int64    `json:"lastTickSeq"`
}

// DecideRenderMode is pure and deterministic:
// ONLY enters "sub-add" when NO primary subtitle track is selected (sid == no) AND sub-visibility is true.
// Whenever ANY primary subtitle (ASS/SRT/VTT/PGS) exists or sub-visibility hides sub-add, selects "osd-pos".
func DecideRenderMode(danmakuEnabled bool, hasActivePrimarySub bool, subVisibility bool) RenderMode {
	if !danmakuEnabled {
		return RenderModeDisabled
	}
	if hasActivePrimarySub || !subVisibility {
		return RenderModeOSDPos
	}
	return RenderModeSubAdd
}

type asyncMsg struct {
	gen int64
	fn  func()
}

type Engine struct {
	cfg      config.Config
	ipc      *ipc.Client
	dandan   *dandan.Client
	catalog  bangumi.Catalog
	comments bangumi.CommentProvider
	cache    *bangumi.LocalCache
	resolver *bangumi.StandaloneResolver

	asyncCh            chan asyncMsg
	fileGen            int64
	fileCtx            context.Context
	fileCancel         context.CancelFunc
	manualDanmakuEpoch int64
	manualAttrEpoch    int64
	searchEpoch        int64

	// Playback state
	currentPath       string
	cacheKey          string
	tracks            []TrackItem
	hasKnownTrackList bool
	rawSid            string
	subVisibility     bool
	paused            bool
	speed             float64
	anchorTimeSec     float64
	anchorWall        time.Time
	osdW              int
	osdH              int

	// Danmaku state
	entries         []dandan.CommentEntry
	prepared        []danmaku.PreparedDanmaku
	preparedW       int
	preparedH       int
	renderMode      RenderMode
	danmakuSid      int64
	tempAssPath     string
	assDirty        bool
	matchTitle      string
	matchMethod     string
	visibleDmCount  int
	lastOsdSentData string
	lastCmdSeq      int64
	tickSeq         atomic.Int64

	// HUD & Bangumi state
	hudMode        osd.HUDMode
	commentsState  osd.CommentsState
	searchState    osd.ManualSearchState
	toastText      string
	toastUntil     time.Time
	lastDebugJSON  string
	lastDebugPush  time.Time
	lastHudModeStr string
}

func NewEngine(cfg config.Config, client *ipc.Client) *Engine {
	dandanClient := dandan.NewClient(cfg)
	catalog := bangumi.NewHTTPCatalog(cfg)
	comments := bangumi.NewHTTPCommentClient(cfg)
	cache := bangumi.NewLocalCache(cfg.CacheDir)
	resolver := bangumi.NewStandaloneResolver(catalog, comments, cache)

	return &Engine{
		cfg:           cfg,
		ipc:           client,
		dandan:        dandanClient,
		catalog:       catalog,
		comments:      comments,
		cache:         cache,
		resolver:      resolver,
		asyncCh:       make(chan asyncMsg, 64),
		subVisibility: true,
		speed:         1.0,
		anchorWall:    time.Now(),
		osdW:          danmaku.CanonicalPlayResX,
		osdH:          danmaku.CanonicalPlayResY,
		renderMode:    RenderModeDisabled,
		hudMode:       osd.HUDNone,
		commentsState: osd.CommentsState{Tab: osd.TabEpisodeComments},
		searchState:   osd.ManualSearchState{Target: osd.SearchTargetDanmaku},
	}
}

func (e *Engine) activeFileCtx(fallback context.Context) context.Context {
	if e.fileCtx != nil {
		return e.fileCtx
	}
	return fallback
}

func (e *Engine) cancelActiveFile() {
	if e.fileCancel != nil {
		e.fileCancel()
		e.fileCancel = nil
	}
	e.fileCtx = nil
}

func (e *Engine) sendAsync(ctx context.Context, msg asyncMsg) {
	if ctx.Err() != nil {
		return
	}
	select {
	case e.asyncCh <- msg:
	case <-ctx.Done():
	case <-e.ipc.Done():
	}
}

func (e *Engine) Run(ctx context.Context) error {
	defer e.cleanupTempAss()
	defer e.cancelActiveFile()

	props := []string{
		"path",
		"pause",
		"time-pos",
		"speed",
		"sid",
		"sub-visibility",
		"osd-dimensions",
		"track-list",
		"user-data/uvu-cmd",
	}
	for i, p := range props {
		if err := e.ipc.ObserveProperty(ctx, int64(i+1), p); err != nil {
			return err
		}
	}

	e.syncInitialProperties(ctx)
	e.syncDebugState(ctx, true)

	frameTicker := time.NewTicker(33 * time.Millisecond)
	defer frameTicker.Stop()

	for {
		select {
		case <-ctx.Done():
			e.shutdownCleanup()
			return nil
		case <-e.ipc.Done():
			e.cleanupTempAss()
			return nil
		case ev := <-e.ipc.Events():
			e.handleIPCEvent(ctx, ev)
		case msg := <-e.asyncCh:
			if msg.gen == e.fileGen || msg.gen == 0 {
				msg.fn()
				e.syncDebugState(ctx, false)
			}
		case <-frameTicker.C:
			if !e.toastTextEmptyAndExpired() && time.Now().After(e.toastUntil) {
				e.toastText = ""
				_ = e.ipc.RemoveOSDOverlay(ctx, osd.OverlayIDToast)
			}
			if e.renderMode == RenderModeOSDPos && !e.paused {
				e.renderDanmakuOSDFrame(ctx)
			}
			if e.cfg.DebugState && time.Since(e.lastDebugPush) >= 250*time.Millisecond {
				e.syncDebugState(ctx, false)
			}
		}
	}
}

func (e *Engine) toastTextEmptyAndExpired() bool {
	return e.toastText == ""
}

func (e *Engine) shutdownCleanup() {
	cctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancel()
	if e.danmakuSid > 0 {
		_, _ = e.ipc.Command(cctx, []any{"sub-remove", e.danmakuSid})
	}
	_ = e.ipc.RemoveOSDOverlay(cctx, osd.OverlayIDDanmaku)
	_ = e.ipc.RemoveOSDOverlay(cctx, osd.OverlayIDHud)
	_ = e.ipc.RemoveOSDOverlay(cctx, osd.OverlayIDToast)
	e.cleanupTempAss()
}

func (e *Engine) cleanupTempAss() {
	if e.tempAssPath != "" {
		_ = os.Remove(e.tempAssPath)
		e.tempAssPath = ""
	}
}
