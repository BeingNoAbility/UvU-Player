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

func parseChoiceStringProp(raw json.RawMessage) (string, bool) {
	if len(raw) == 0 || string(raw) == "null" {
		return "", false
	}
	var s string
	if json.Unmarshal(raw, &s) == nil && s != "" {
		return s, true
	}
	var b bool
	if json.Unmarshal(raw, &b) == nil {
		if b {
			return "yes", true
		}
		return "no", true
	}
	return "", false
}

func (e *Engine) syncInitialProperties(ctx context.Context) {
	if raw, err := e.ipc.GetPropertyRaw(ctx, "secondary-sub-ass-override"); err == nil {
		if val, ok := parseChoiceStringProp(raw); ok {
			e.secondarySubSupported = true
			e.savedSecondaryAssOverride = val
		}
	}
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
	if raw, err := e.ipc.GetPropertyRaw(ctx, "secondary-sub-visibility"); err == nil {
		var vis bool
		if json.Unmarshal(raw, &vis) == nil {
			e.secondarySubVisibility = vis
		}
	}
	if raw, err := e.ipc.GetPropertyRaw(ctx, "sid"); err == nil {
		e.applySid(raw)
	}
	if raw, err := e.ipc.GetPropertyRaw(ctx, "secondary-sid"); err == nil {
		e.applySecondarySid(raw)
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
	case "end-file", "start-file":
		e.onFileTransitionStart(ctx)
	case "file-loaded":
		e.fileTransitioning = false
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
			if raw, err := e.ipc.GetPropertyRaw(ctx, "secondary-sid"); err == nil {
				e.applySecondarySid(raw)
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
			// As soon as mpv changes path (or clears it during loadfile teardown), lock out
			// refreshRenderMode immediately so transient sid=no/track-list=[] events before
			// file-loaded can NEVER inject a stale sub-add select into the incoming file!
			var nextPath string
			_ = json.Unmarshal(ev.Data, &nextPath)
			if e.currentPath != "" && nextPath != e.currentPath {
				e.onFileTransitionStart(ctx)
			}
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
		case "secondary-sid":
			e.applySecondarySid(ev.Data)
			e.refreshRenderMode(ctx)
			e.syncDebugState(ctx, true)
		case "sub-visibility":
			var vis bool
			if json.Unmarshal(ev.Data, &vis) == nil {
				e.subVisibility = vis
				e.refreshRenderMode(ctx)
				e.syncDebugState(ctx, true)
			}
		case "secondary-sub-visibility":
			var vis bool
			if json.Unmarshal(ev.Data, &vis) == nil {
				e.secondarySubVisibility = vis
				e.refreshRenderMode(ctx)
				e.syncDebugState(ctx, true)
			}
		case "track-list":
			prevHadMediaTrack := e.hasNonDanmakuMediaTrack()
			if prevHadMediaTrack && isTrackListEmpty(ev.Data) {
				// mpv emits track-list=[] BEFORE end-file and path=null during loadfile teardown.
				// Run onFileTransitionStart BEFORE applyTrackList clears e.danmakuSid so secondary-sid="no"
				// and sid="auto" are reliably restored before Episode N+1 opens!
				e.onFileTransitionStart(ctx)
				e.applyTrackList(ctx, ev.Data)
				e.syncDebugState(ctx, true)
				break
			}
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

func isTrackListEmpty(raw json.RawMessage) bool {
	var items []TrackItem
	if json.Unmarshal(raw, &items) != nil {
		return false
	}
	return len(items) == 0
}

func parseTrackIDProp(raw json.RawMessage) string {
	if len(raw) == 0 || string(raw) == "null" || string(raw) == "false" || string(raw) == `"no"` || string(raw) == `""` {
		return "no"
	}
	var id int64
	if json.Unmarshal(raw, &id) == nil {
		return strconv.FormatInt(id, 10)
	}
	var s string
	if json.Unmarshal(raw, &s) == nil {
		s = strings.TrimSpace(s)
		if s == "" || s == "no" || s == "false" {
			return "no"
		}
		return s
	}
	return "no"
}

func (e *Engine) applySid(raw json.RawMessage) {
	e.rawSid = parseTrackIDProp(raw)
}

func (e *Engine) applySecondarySid(raw json.RawMessage) {
	e.rawSecondarySid = parseTrackIDProp(raw)
}

func (e *Engine) isDanmakuTrack(t TrackItem) bool {
	return (e.danmakuSid > 0 && t.ID == e.danmakuSid) ||
		t.Title == "UvU Danmaku" ||
		(e.tempAssPath != "" && t.ExternalFilename == e.tempAssPath)
}

func (e *Engine) hasNonDanmakuMediaTrack() bool {
	for _, t := range e.tracks {
		if t.Type == "video" || t.Type == "audio" || (t.Type == "sub" && !e.isDanmakuTrack(t)) {
			return true
		}
	}
	return false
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
			if foundDanmaku == 0 && e.danmakuSid > 0 {
				oldStr := strconv.FormatInt(e.danmakuSid, 10)
				if e.rawSid == oldStr {
					e.rawSid = "no"
				}
				if e.rawSecondarySid == oldStr {
					e.rawSecondarySid = "no"
				}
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
	// Parse track-list using mpv's 0-based main-selection (0=primary, 1=secondary, nil=unselected)
	// so secondary tracks are NEVER confused with primary sid, and our injected "UvU Danmaku"
	// track is NEVER misidentified as a primary subtitle.
	for _, t := range e.tracks {
		if t.Type != "sub" || e.isDanmakuTrack(t) {
			continue
		}
		idStr := strconv.FormatInt(t.ID, 10)
		if t.MainSelection != nil {
			if *t.MainSelection == 0 {
				return true, idStr
			}
			continue
		}
		if e.rawSid != "" && e.rawSid != "no" && e.rawSid == idStr {
			return true, idStr
		}
		if t.Selected && (e.rawSecondarySid == "" || e.rawSecondarySid == "no" || e.rawSecondarySid != idStr) {
			return true, idStr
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

func (e *Engine) userSecondarySubState() (bool, string) {
	for _, t := range e.tracks {
		if t.Type != "sub" || e.isDanmakuTrack(t) {
			continue
		}
		idStr := strconv.FormatInt(t.ID, 10)
		if t.MainSelection != nil && *t.MainSelection == 1 {
			return true, idStr
		}
		if e.rawSecondarySid != "" && e.rawSecondarySid != "no" && e.rawSecondarySid != "auto" && e.rawSecondarySid == idStr {
			return true, idStr
		}
	}
	if e.rawSecondarySid != "" && e.rawSecondarySid != "no" && e.rawSecondarySid != "auto" {
		if e.danmakuSid > 0 && e.rawSecondarySid == strconv.FormatInt(e.danmakuSid, 10) {
			return false, "no"
		}
		return true, e.rawSecondarySid
	}
	return false, "no"
}

func (e *Engine) currentVideoTime() float64 {
	if e.paused {
		return e.anchorTimeSec
	}
	return e.anchorTimeSec + time.Since(e.anchorWall).Seconds()*e.speed
}

func (e *Engine) restoreSecondaryAssOverride(ctx context.Context) {
	if !e.secondaryAssOverrideModified {
		return
	}
	restoreVal := e.savedSecondaryAssOverride
	if restoreVal == "" {
		restoreVal = "strip"
	}
	_ = e.ipc.SetProperty(ctx, "secondary-sub-ass-override", restoreVal)
	e.secondaryAssOverrideModified = false
}

func (e *Engine) removeDanmakuTrack(ctx context.Context) {
	if e.danmakuSid > 0 {
		removed := e.danmakuSid
		removedStr := strconv.FormatInt(removed, 10)
		// Query live secondary-sid before clearing: on mpv >= 0.39, track-list with user's new
		// main-selection=1 can arrive BEFORE secondary-sid property-change; relying on stale
		// e.rawSecondarySid would overwrite the user's newly selected secondary subtitle with "no"!
		if raw, err := e.ipc.GetPropertyRaw(ctx, "secondary-sid"); err == nil {
			e.applySecondarySid(raw)
		}
		if e.rawSecondarySid == removedStr {
			_ = e.ipc.SetProperty(ctx, "secondary-sid", "no")
			e.rawSecondarySid = "no"
		}
		_, _ = e.ipc.Command(ctx, []any{"sub-remove", removed})
		if e.rawSid == removedStr {
			e.rawSid = "no"
		}
		e.danmakuSid = 0
		_ = e.ipc.SetProperty(ctx, "user-data/uvu-danmaku-sid", 0)
	}
}

func (e *Engine) onFileTransitionStart(ctx context.Context) {
	e.fileTransitioning = true
	e.cancelActiveFile()
	e.restoreSecondaryAssOverride(ctx)
	// Clear our own injected secondary-sid before the next file opens so mpv's persistent
	// secondary-sid option does NOT accidentally bind Episode N+1's embedded sub #2 as secondary!
	if e.danmakuSid > 0 {
		removedStr := strconv.FormatInt(e.danmakuSid, 10)
		if raw, err := e.ipc.GetPropertyRaw(ctx, "secondary-sid"); err == nil {
			e.applySecondarySid(raw)
		}
		if e.rawSecondarySid == removedStr {
			_ = e.ipc.SetProperty(ctx, "secondary-sid", "no")
			e.rawSecondarySid = "no"
		}
		// Similarly, if Mode A selected our danmaku track as sid, restore sid=auto so Episode N+1
		// picks its own default subtitle cleanly instead of inheriting a stale numeric sid!
		if raw, err := e.ipc.GetPropertyRaw(ctx, "sid"); err == nil {
			e.applySid(raw)
		}
		if e.rawSid == removedStr {
			_ = e.ipc.SetProperty(ctx, "sid", "auto")
			e.rawSid = "auto"
		}
	}
	e.danmakuSid = 0
	_ = e.ipc.SetProperty(ctx, "user-data/uvu-danmaku-sid", 0)
	e.entries = nil
	e.prepared = nil
	e.renderMode = RenderModeDisabled
	e.cleanupTempAss()
	if e.lastOsdSentData != "" {
		_ = e.ipc.RemoveOSDOverlay(ctx, osd.OverlayIDDanmaku)
		e.lastOsdSentData = ""
	}
	e.visibleDmCount = 0
}

func (e *Engine) refreshRenderMode(ctx context.Context) {
	if e.fileTransitioning || e.rawSid == "auto" {
		// mpv is transitioning files or has not settled automatic subtitle selection yet; never inject sub-add early.
		return
	}
	hasPrimary, _ := e.primarySubState()
	hasUserSecondary, _ := e.userSecondarySubState()
	target := DecideRenderMode(
		e.cfg.DanmakuEnabled,
		hasPrimary,
		e.subVisibility,
		e.secondarySubSupported,
		e.secondarySubVisibility,
		hasUserSecondary,
	)
	prev := e.renderMode
	e.renderMode = target

	if prev == RenderModeSecondarySub && target != RenderModeSecondarySub {
		e.restoreSecondaryAssOverride(ctx)
	}

	switch target {
	case RenderModeDisabled:
		e.removeDanmakuTrack(ctx)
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

	case RenderModeSecondarySub:
		if e.lastOsdSentData != "" {
			_ = e.ipc.RemoveOSDOverlay(ctx, osd.OverlayIDDanmaku)
			e.lastOsdSentData = ""
		}
		if len(e.entries) > 0 {
			attached := true
			if prev != RenderModeSecondarySub || e.assDirty {
				attached = e.applySecondarySubASS(ctx)
			} else if e.rawSecondarySid == "no" && e.danmakuSid > 0 {
				e.ensureSecondaryAssOverrideNo(ctx)
				if err := e.ipc.SetProperty(ctx, "secondary-sid", e.danmakuSid); err == nil {
					e.rawSecondarySid = strconv.FormatInt(e.danmakuSid, 10)
				} else {
					attached = false
				}
			}
			if !attached {
				e.restoreSecondaryAssOverride(ctx)
				e.removeDanmakuTrack(ctx)
				e.cleanupTempAss()
				e.renderMode = RenderModeOSDPos
				e.ensurePrepared()
				e.renderDanmakuOSDFrame(ctx)
			}
		}

	case RenderModeOSDPos:
		// Never steal primary sid or user's secondary-sid! Remove only our own injected track if one existed.
		e.removeDanmakuTrack(ctx)
		e.cleanupTempAss()
		e.ensurePrepared()
		e.renderDanmakuOSDFrame(ctx)
	}
}

func (e *Engine) ensureSecondaryAssOverrideNo(ctx context.Context) {
	if !e.secondaryAssOverrideModified {
		if raw, err := e.ipc.GetPropertyRaw(ctx, "secondary-sub-ass-override"); err == nil {
			if cur, ok := parseChoiceStringProp(raw); ok {
				e.savedSecondaryAssOverride = cur
			}
		}
		_ = e.ipc.SetProperty(ctx, "secondary-sub-ass-override", "no")
		e.secondaryAssOverrideModified = true
	}
}

func (e *Engine) writeTempASSFile() (string, bool) {
	content := danmaku.BuildASSFile(e.entries, e.effectiveDanmakuConfig())
	tmpFile, err := os.CreateTemp("", "uvu-danmaku-*.ass")
	if err != nil {
		return "", false
	}
	tmpPath := tmpFile.Name()
	_, werr := tmpFile.WriteString(content)
	_ = tmpFile.Close()
	if werr != nil {
		_ = os.Remove(tmpPath)
		return "", false
	}
	return tmpPath, true
}

func (e *Engine) applySubAddASS(ctx context.Context) {
	e.removeDanmakuTrack(ctx)
	e.cleanupTempAss()
	tmpPath, ok := e.writeTempASSFile()
	if !ok {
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

// applySecondarySubASS attaches danmaku on mpv >= 0.39 using `sub-add <path> auto` (NEVER `select`,
// guaranteeing primary subtitle sid is never hijacked), then routes it to `secondary-sid` with
// `secondary-sub-ass-override=no` (saving the original value to restore on every exit).
// Returns false on any IPC failure so refreshRenderMode can restore override and fall back to osd-pos.
func (e *Engine) applySecondarySubASS(ctx context.Context) bool {
	e.removeDanmakuTrack(ctx)
	e.cleanupTempAss()
	tmpPath, ok := e.writeTempASSFile()
	if !ok {
		return false
	}
	e.tempAssPath = tmpPath
	e.assDirty = false
	if _, err := e.ipc.Command(ctx, []any{"sub-add", tmpPath, "auto", "UvU Danmaku"}); err != nil {
		return false
	}
	if raw, gerr := e.ipc.GetPropertyRaw(ctx, "track-list"); gerr == nil {
		e.applyTrackList(ctx, raw)
	}
	if e.danmakuSid <= 0 {
		return false
	}
	e.ensureSecondaryAssOverrideNo(ctx)
	if err := e.ipc.SetProperty(ctx, "secondary-sid", e.danmakuSid); err != nil {
		return false
	}
	e.rawSecondarySid = strconv.FormatInt(e.danmakuSid, 10)
	return true
}

func (e *Engine) ensurePrepared() {
	w, h := e.osdW, e.osdH
	if w <= 0 || h <= 0 {
		w, h = danmaku.CanonicalPlayResX, danmaku.CanonicalPlayResY
	}
	if e.prepared == nil || e.preparedW != w || e.preparedH != h {
		e.prepared = danmaku.PrepareLayout(e.entries, e.effectiveDanmakuConfig(), w, h)
		e.preparedW = w
		e.preparedH = h
	}
}

func (e *Engine) renderDanmakuOSDFrame(ctx context.Context) {
	e.ensurePrepared()
	frame := danmaku.RenderOSDFrame(e.prepared, e.currentVideoTime(), e.effectiveDanmakuConfig(), e.osdW, e.osdH)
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
	_, userSecondarySid := e.userSecondarySubState()
	secSid := e.rawSecondarySid
	if secSid == "" {
		secSid = userSecondarySid
	}
	var subjID, epID int64
	if e.commentsState.SubjectID != nil {
		subjID = *e.commentsState.SubjectID
	}
	if e.commentsState.EpisodeID != nil {
		epID = *e.commentsState.EpisodeID
	}
	totalItems := len(e.commentsState.Threads)
	selectedIdx := e.commentsState.SelectedIdx
	if e.hudMode == osd.HUDManualMatch {
		if e.searchState.PickingEpisodes {
			totalItems = len(e.searchState.AllEpisodes)
		} else {
			totalItems = len(e.searchState.AllCandidates)
		}
		selectedIdx = e.searchState.SelectedIdx
	} else if e.commentsState.Tab == osd.TabSubjectReviews {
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
		PID:                   os.Getpid(),
		Path:                  e.currentPath,
		RenderMode:            string(e.renderMode),
		PrimarySid:            primarySid,
		SecondarySid:          secSid,
		SecondarySubSupported: e.secondarySubSupported,
		DanmakuSid:            e.danmakuSid,
		DanmakuEnabled:        e.cfg.DanmakuEnabled,
		DanmakuCount:          len(e.entries),
		VisibleDanmakuCount:   e.visibleDmCount,
		OSDWidth:              e.osdW,
		OSDHeight:             e.osdH,
		Paused:                e.paused,
		TimePos:               e.currentVideoTime(),
		OffsetSec:             e.sessionOffsetSec,
		MatchTitle:            e.matchTitle,
		MatchMethod:           e.matchMethod,
		BangumiSubjectID:      subjID,
		BangumiEpisodeID:      epID,
		BangumiConflict:       e.commentsState.Conflict,
		HUDMode:               string(e.hudMode),
		HUDTab:                string(e.commentsState.Tab),
		HUDPage:               e.searchState.Page,
		HUDTotalItems:         totalItems,
		HUDSelectedIdx:        selectedIdx,
		HUDSpoilerRevealed:    e.commentsState.SpoilerRevealed,
		HUDVisibleLines:       visLines,
		CandidateCount:        len(e.searchState.Candidates),
		CustomPromptActive:    e.searchState.PromptActive,
		LastTickSeq:           e.tickSeq.Load(),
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
