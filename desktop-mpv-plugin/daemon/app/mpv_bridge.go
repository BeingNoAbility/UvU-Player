package app

import (
	"context"
	"encoding/json"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/danmaku"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/ipc"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/osd"
)

func (e *Engine) syncInitialProperties(ctx context.Context) {
	if raw, err := e.ipc.GetPropertyRaw(ctx, "osd-dimensions"); err == nil {
		e.applyOSDDimensions(raw)
	}
	if raw, err := e.ipc.GetPropertyRaw(ctx, "pause"); err == nil {
		var p bool
		if json.Unmarshal(raw, &p) == nil {
			e.paused = p
		}
	}
	if raw, err := e.ipc.GetPropertyRaw(ctx, "speed"); err == nil {
		var sp float64
		if json.Unmarshal(raw, &sp) == nil && sp > 0 {
			e.speed = sp
		}
	}
	if raw, err := e.ipc.GetPropertyRaw(ctx, "time-pos"); err == nil {
		var tp float64
		if json.Unmarshal(raw, &tp) == nil {
			e.anchorTimeSec = tp
			e.anchorWall = time.Now()
		}
	}
	if raw, err := e.ipc.GetPropertyRaw(ctx, "sub-visibility"); err == nil {
		var vis bool
		if json.Unmarshal(raw, &vis) == nil {
			e.subVisibility = vis
		}
	}
	if raw, err := e.ipc.GetPropertyRaw(ctx, "sid"); err == nil {
		e.applySid(raw)
	}
	if raw, err := e.ipc.GetPropertyRaw(ctx, "track-list"); err == nil {
		e.applyTrackList(ctx, raw)
	}
	if raw, err := e.ipc.GetPropertyRaw(ctx, "path"); err == nil {
		var p string
		if json.Unmarshal(raw, &p) == nil && p != "" {
			e.onMediaLoaded(ctx, p)
		}
	}
}

func (e *Engine) handleIPCEvent(ctx context.Context, ev ipc.Event) {
	switch ev.Event {
	case "file-loaded":
		if raw, err := e.ipc.GetPropertyRaw(ctx, "path"); err == nil {
			var p string
			if json.Unmarshal(raw, &p) == nil && p != "" {
				e.onMediaLoaded(ctx, p)
			}
		}
	case "seek", "playback-restart":
		if raw, err := e.ipc.GetPropertyRaw(ctx, "time-pos"); err == nil {
			var tp float64
			if json.Unmarshal(raw, &tp) == nil {
				e.anchorTimeSec = tp
				e.anchorWall = time.Now()
			}
		}
		if e.rawSid == "auto" {
			if raw, err := e.ipc.GetPropertyRaw(ctx, "sid"); err == nil {
				e.applySid(raw)
			}
			if raw, err := e.ipc.GetPropertyRaw(ctx, "track-list"); err == nil {
				e.applyTrackList(ctx, raw)
			}
			if e.rawSid == "auto" {
				e.rawSid = "no"
			}
			e.refreshRenderMode(ctx)
		} else if e.renderMode == RenderModeOSDPos {
			e.renderDanmakuOSDFrame(ctx)
		}
		e.syncDebugState(ctx, true)
	case "property-change":
		switch ev.Name {
		case "path":
			// Track list and sid settle cleanly on "file-loaded"; avoid racing mid-loadfile on raw path change.
		case "pause":
			var p bool
			if json.Unmarshal(ev.Data, &p) == nil {
				wasPaused := e.paused
				e.paused = p
				if raw, err := e.ipc.GetPropertyRaw(ctx, "time-pos"); err == nil {
					var tp float64
					if json.Unmarshal(raw, &tp) == nil {
						e.anchorTimeSec = tp
					}
				}
				e.anchorWall = time.Now()
				if e.renderMode == RenderModeOSDPos && !wasPaused && e.paused {
					e.renderDanmakuOSDFrame(ctx)
				}
				e.syncDebugState(ctx, true)
			}
		case "time-pos":
			var tp float64
			if json.Unmarshal(ev.Data, &tp) == nil {
				e.anchorTimeSec = tp
				e.anchorWall = time.Now()
				if e.renderMode == RenderModeOSDPos && e.paused {
					e.renderDanmakuOSDFrame(ctx)
				}
			}
		case "speed":
			var sp float64
			if json.Unmarshal(ev.Data, &sp) == nil && sp > 0 {
				e.anchorTimeSec = e.currentVideoTime()
				e.anchorWall = time.Now()
				e.speed = sp
			}
		case "sid":
			e.applySid(ev.Data)
			e.refreshRenderMode(ctx)
			e.syncDebugState(ctx, true)
		case "sub-visibility":
			var vis bool
			if json.Unmarshal(ev.Data, &vis) == nil {
				e.subVisibility = vis
				e.refreshRenderMode(ctx)
				e.syncDebugState(ctx, true)
			}
		case "track-list":
			e.applyTrackList(ctx, ev.Data)
			e.refreshRenderMode(ctx)
			e.syncDebugState(ctx, true)
		case "osd-dimensions":
			e.applyOSDDimensions(ev.Data)
			if e.renderMode == RenderModeOSDPos {
				e.ensurePrepared()
				e.renderDanmakuOSDFrame(ctx)
			}
			e.syncDebugState(ctx, true)
		case "user-data/uvu-cmd":
			e.handleUserCmd(ctx, ev.Data)
		}
	}
}

func (e *Engine) applySid(raw json.RawMessage) {
	if len(raw) == 0 || string(raw) == "null" || string(raw) == "false" || string(raw) == `"no"` || string(raw) == `""` {
		e.rawSid = "no"
		return
	}
	var id int64
	if json.Unmarshal(raw, &id) == nil {
		e.rawSid = strconv.FormatInt(id, 10)
		return
	}
	var s string
	if json.Unmarshal(raw, &s) == nil {
		s = strings.TrimSpace(s)
		if s == "" || s == "no" || s == "false" {
			e.rawSid = "no"
		} else {
			e.rawSid = s
		}
	}
}

func (e *Engine) applyTrackList(ctx context.Context, raw json.RawMessage) {
	var items []TrackItem
	if json.Unmarshal(raw, &items) == nil {
		e.hasKnownTrackList = true
		e.tracks = items
		var foundDanmaku int64
		for _, t := range items {
			if t.Type == "sub" && (t.Title == "UvU Danmaku" || (e.tempAssPath != "" && t.ExternalFilename == e.tempAssPath)) {
				foundDanmaku = t.ID
				break
			}
		}
		if foundDanmaku != e.danmakuSid {
			if foundDanmaku == 0 && e.danmakuSid > 0 && e.rawSid == strconv.FormatInt(e.danmakuSid, 10) {
				e.rawSid = "no"
			}
			e.danmakuSid = foundDanmaku
			_ = e.ipc.SetProperty(ctx, "user-data/uvu-danmaku-sid", foundDanmaku)
		}
	}
}

func (e *Engine) applyOSDDimensions(raw json.RawMessage) {
	var dim OSDDimensions
	if json.Unmarshal(raw, &dim) == nil {
		if dim.W > 0 && dim.H > 0 {
			e.osdW = dim.W
			e.osdH = dim.H
			return
		}
	}
	e.osdW = danmaku.CanonicalPlayResX
	e.osdH = danmaku.CanonicalPlayResY
}

func (e *Engine) primarySubState() (bool, string) {
	// Check track-list first so our injected "UvU Danmaku" track is NEVER misidentified as a primary subtitle.
	for _, t := range e.tracks {
		if t.Type != "sub" {
			continue
		}
		isDanmaku := (e.danmakuSid > 0 && t.ID == e.danmakuSid) ||
			t.Title == "UvU Danmaku" ||
			(e.tempAssPath != "" && t.ExternalFilename == e.tempAssPath)
		if isDanmaku {
			continue
		}
		if t.Selected || (e.rawSid != "" && e.rawSid != "no" && e.rawSid == strconv.FormatInt(t.ID, 10)) {
			return true, strconv.FormatInt(t.ID, 10)
		}
	}
	if !e.hasKnownTrackList && e.rawSid != "" && e.rawSid != "no" {
		if e.danmakuSid > 0 && e.rawSid == strconv.FormatInt(e.danmakuSid, 10) {
			return false, "no"
		}
		return true, e.rawSid
	}
	return false, "no"
}

func (e *Engine) currentVideoTime() float64 {
	if e.paused {
		return e.anchorTimeSec
	}
	return e.anchorTimeSec + time.Since(e.anchorWall).Seconds()*e.speed
}

func (e *Engine) refreshRenderMode(ctx context.Context) {
	if e.rawSid == "auto" {
		// mpv has not settled initial automatic subtitle track selection yet; never inject sub-add early.
		return
	}
	hasPrimary, _ := e.primarySubState()
	target := DecideRenderMode(e.cfg.DanmakuEnabled, hasPrimary, e.subVisibility)
	prev := e.renderMode
	e.renderMode = target

	switch target {
	case RenderModeDisabled:
		if e.danmakuSid > 0 {
			_, _ = e.ipc.Command(ctx, []any{"sub-remove", e.danmakuSid})
			e.danmakuSid = 0
			_ = e.ipc.SetProperty(ctx, "user-data/uvu-danmaku-sid", 0)
		}
		e.cleanupTempAss()
		if e.lastOsdSentData != "" {
			_ = e.ipc.RemoveOSDOverlay(ctx, osd.OverlayIDDanmaku)
			e.lastOsdSentData = ""
		}
		e.visibleDmCount = 0

	case RenderModeSubAdd:
		if e.lastOsdSentData != "" {
			_ = e.ipc.RemoveOSDOverlay(ctx, osd.OverlayIDDanmaku)
			e.lastOsdSentData = ""
		}
		if len(e.entries) > 0 {
			if prev != RenderModeSubAdd || e.assDirty {
				e.applySubAddASS(ctx)
			} else if e.rawSid == "no" && e.danmakuSid > 0 {
				_ = e.ipc.SetProperty(ctx, "sid", e.danmakuSid)
				e.rawSid = strconv.FormatInt(e.danmakuSid, 10)
			}
		}

	case RenderModeOSDPos:
		// Never steal primary sid! Remove our own injected sub-add track if one existed.
		if e.danmakuSid > 0 {
			_, _ = e.ipc.Command(ctx, []any{"sub-remove", e.danmakuSid})
			e.danmakuSid = 0
			_ = e.ipc.SetProperty(ctx, "user-data/uvu-danmaku-sid", 0)
		}
		e.cleanupTempAss()
		e.ensurePrepared()
		e.renderDanmakuOSDFrame(ctx)
	}
}

func (e *Engine) applySubAddASS(ctx context.Context) {
	if e.danmakuSid > 0 {
		removed := e.danmakuSid
		_, _ = e.ipc.Command(ctx, []any{"sub-remove", removed})
		if e.rawSid == strconv.FormatInt(removed, 10) {
			e.rawSid = "no"
		}
		e.danmakuSid = 0
		_ = e.ipc.SetProperty(ctx, "user-data/uvu-danmaku-sid", 0)
	}
	e.cleanupTempAss()
	content := danmaku.BuildASSFile(e.entries, e.cfg)
	tmpFile, err := os.CreateTemp("", "uvu-danmaku-*.ass")
	if err != nil {
		return
	}
	tmpPath := tmpFile.Name()
	_, werr := tmpFile.WriteString(content)
	_ = tmpFile.Close()
	if werr != nil {
		_ = os.Remove(tmpPath)
		return
	}
	e.tempAssPath = tmpPath
	e.assDirty = false
	if _, err := e.ipc.Command(ctx, []any{"sub-add", tmpPath, "select", "UvU Danmaku"}); err == nil {
		if raw, gerr := e.ipc.GetPropertyRaw(ctx, "track-list"); gerr == nil {
			e.applyTrackList(ctx, raw)
		}
		if raw, gerr := e.ipc.GetPropertyRaw(ctx, "sid"); gerr == nil {
			var sidNum int64
			if json.Unmarshal(raw, &sidNum) == nil && sidNum > 0 {
				e.danmakuSid = sidNum
				e.rawSid = strconv.FormatInt(sidNum, 10)
				_ = e.ipc.SetProperty(ctx, "user-data/uvu-danmaku-sid", sidNum)
			}
		}
	}
}

func (e *Engine) ensurePrepared() {
	w, h := e.osdW, e.osdH
	if w <= 0 || h <= 0 {
		w, h = danmaku.CanonicalPlayResX, danmaku.CanonicalPlayResY
	}
	if e.prepared == nil || e.preparedW != w || e.preparedH != h {
		e.prepared = danmaku.PrepareLayout(e.entries, e.cfg, w, h)
		e.preparedW = w
		e.preparedH = h
	}
}

func (e *Engine) renderDanmakuOSDFrame(ctx context.Context) {
	e.ensurePrepared()
	frame := danmaku.RenderOSDFrame(e.prepared, e.currentVideoTime(), e.cfg, e.osdW, e.osdH)
	e.visibleDmCount = frame.VisibleCount
	e.tickSeq.Add(1)
	if frame.Data == e.lastOsdSentData {
		return
	}
	e.lastOsdSentData = frame.Data
	if frame.Data == "" {
		_ = e.ipc.RemoveOSDOverlay(ctx, osd.OverlayIDDanmaku)
		return
	}
	_ = e.ipc.ShowOSDOverlay(ctx, osd.OverlayIDDanmaku, frame.Data, frame.ResX, frame.ResY)
}

func (e *Engine) showToast(ctx context.Context, msg string) {
	e.toastText = msg
	e.toastUntil = time.Now().Add(3500 * time.Millisecond)
	_ = e.ipc.ShowOSDOverlay(ctx, osd.OverlayIDToast, osd.RenderToast(msg), danmaku.CanonicalPlayResX, danmaku.CanonicalPlayResY)
}

func (e *Engine) syncDebugState(ctx context.Context, force bool) {
	if !e.cfg.DebugState {
		return
	}
	_, primarySid := e.primarySubState()
	var subjID, epID int64
	if e.commentsState.SubjectID != nil {
		subjID = *e.commentsState.SubjectID
	}
	if e.commentsState.EpisodeID != nil {
		epID = *e.commentsState.EpisodeID
	}
	totalItems := len(e.commentsState.Threads)
	if e.commentsState.Tab == osd.TabSubjectReviews {
		totalItems = len(e.commentsState.Reviews)
	}
	var visLines []string
	switch e.hudMode {
	case osd.HUDComments:
		visLines = osd.RenderCommentsHUD(e.commentsState).VisibleLines
	case osd.HUDManualMatch:
		visLines = osd.RenderManualSearchHUD(e.searchState).VisibleLines
	}

	snap := DebugSnapshot{
		PID:                 os.Getpid(),
		Path:                e.currentPath,
		RenderMode:          string(e.renderMode),
		PrimarySid:          primarySid,
		DanmakuSid:          e.danmakuSid,
		DanmakuEnabled:      e.cfg.DanmakuEnabled,
		DanmakuCount:        len(e.entries),
		VisibleDanmakuCount: e.visibleDmCount,
		OSDWidth:            e.osdW,
		OSDHeight:           e.osdH,
		Paused:              e.paused,
		TimePos:             e.currentVideoTime(),
		OffsetSec:           e.cfg.DanmakuOffsetSec,
		MatchTitle:          e.matchTitle,
		MatchMethod:         e.matchMethod,
		BangumiSubjectID:    subjID,
		BangumiEpisodeID:    epID,
		BangumiConflict:     e.commentsState.Conflict,
		HUDMode:             string(e.hudMode),
		HUDTab:              string(e.commentsState.Tab),
		HUDTotalItems:       totalItems,
		HUDSelectedIdx:      e.commentsState.SelectedIdx,
		HUDSpoilerRevealed:  e.commentsState.SpoilerRevealed,
		HUDVisibleLines:     visLines,
		CandidateCount:      len(e.searchState.Candidates),
		CustomPromptActive:  e.searchState.PromptActive,
		LastTickSeq:         e.tickSeq.Load(),
	}
	raw, err := json.Marshal(snap)
	if err != nil {
		return
	}
	s := string(raw)
	if !force && s == e.lastDebugJSON {
		return
	}
	e.lastDebugJSON = s
	e.lastDebugPush = time.Now()
	_ = e.ipc.SetProperty(ctx, "user-data/uvu-osd-debug", s)
}
