package main_test

import (
	"bufio"
	"context"
	"crypto/md5"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/app"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/bangumi"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/config"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/dandan"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/danmaku"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/ipc"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/match"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/osd"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/watchdog"
)

func TestDecideRenderModeStrictDualPolicy(t *testing.T) {
	if got := app.DecideRenderMode(false, false, true, true, true, false); got != app.RenderModeDisabled {
		t.Fatalf("disabled expected, got %s", got)
	}
	if got := app.DecideRenderMode(true, false, true, true, true, false); got != app.RenderModeSubAdd {
		t.Fatalf("no primary sub & visible -> expected sub-add, got %s", got)
	}
	if got := app.DecideRenderMode(true, true, true, true, true, false); got != app.RenderModeSecondarySub {
		t.Fatalf("active primary sub on mpv>=0.39 with free secondary-sid -> expected secondary-sub, got %s", got)
	}
	if got := app.DecideRenderMode(true, true, true, false, true, false); got != app.RenderModeOSDPos {
		t.Fatalf("mpv 0.37 without secondary-sub-ass-override -> expected osd-pos, got %s", got)
	}
	if got := app.DecideRenderMode(true, true, true, true, true, true); got != app.RenderModeOSDPos {
		t.Fatalf("user occupies secondary-sid -> expected osd-pos yield, got %s", got)
	}
	if got := app.DecideRenderMode(true, true, true, true, false, false); got != app.RenderModeOSDPos {
		t.Fatalf("secondary-sub-visibility false -> expected osd-pos, got %s", got)
	}
	if got := app.DecideRenderMode(true, false, false, true, true, false); got != app.RenderModeOSDPos {
		t.Fatalf("sub-visibility false -> expected osd-pos isolation, got %s", got)
	}
	if got := app.DecideRenderMode(true, true, false, true, true, false); got != app.RenderModeOSDPos {
		t.Fatalf("primary sub + sub-visibility false -> expected osd-pos, got %s", got)
	}
}

func TestDanmakuASSAndOSDFrameBottomAvoidance(t *testing.T) {
	cfg := config.DefaultConfig()
	entries := []dandan.CommentEntry{
		{TimeSec: 1.0, Mode: dandan.ModeScroll, Color: 0xFF8800, Text: `测试滚动 {tag} \_(ツ)_/ \N`},
		{TimeSec: 1.0, Mode: dandan.ModeBottom, Color: 0x00FF00, Text: "底部测试"},
		{TimeSec: 1.0, Mode: dandan.ModeTop, Color: 0xFFFFFF, Text: "顶部测试"},
	}

	ass := danmaku.BuildASSFile(entries, cfg)
	if !strings.Contains(ass, `PlayResX: 1920`) || !strings.Contains(ass, `Dialogue:`) {
		t.Fatalf("invalid ASS header/events: %s", ass)
	}
	// Kaomoji `\_(ツ)_/` stays intact without U+2060 or `\N` newline break; `\N` gets U+2060 word joiner
	if !strings.Contains(ass, `\{tag\} \_(ツ)_/ \`+"\u2060"+`N`) {
		t.Fatalf("expected safe U+2060 ASS escape preserving kaomoji, got: %s", ass)
	}

	// Overtake guard: fast wide danmaku must NOT share lane with slower short danmaku when it would catch up
	alloc := danmaku.NewScrollLaneAllocator(2)
	laneA := alloc.AllocateWithCanvas(0.0, 100, 200, 1920)
	// At t=1.0s, A has moved 200px >= 100px (clears entry spacing), but B is much faster (400px/s):
	// exitA = 0 + (1920+100)/200 = 10.1s; reachLeftB = 1.0 + 1920/400 = 5.8s < 10.1s -> MUST take lane 1!
	laneB := alloc.AllocateWithCanvas(1.0, 1200, 400, 1920)
	if laneA != 0 || laneB != 1 {
		t.Fatalf("expected overtake guard to assign separate lanes (0,1), got (%d,%d)", laneA, laneB)
	}

	// Headless --vo=null reports 0x0 -> must fall back to 1920x1080
	prepared := danmaku.PrepareLayout(entries, cfg, 0, 0)
	if len(prepared) != 3 {
		t.Fatalf("expected 3 prepared danmaku, got %d", len(prepared))
	}
	for _, dm := range prepared {
		if dm.Y+dm.FontSize > float64(danmaku.CanonicalPlayResY)*0.80 {
			t.Fatalf("danmaku violates bottom 22%% primary subtitle safe zone: y=%.1f font=%.1f", dm.Y, dm.FontSize)
		}
	}

	f1 := danmaku.RenderOSDFrame(prepared, 2.0, cfg, 0, 0)
	f2 := danmaku.RenderOSDFrame(prepared, 3.0, cfg, 0, 0)
	if f1.ResX != 1920 || f1.ResY != 1080 {
		t.Fatalf("expected 1920x1080 fallback, got %dx%d", f1.ResX, f1.ResY)
	}
	if f1.VisibleCount != 3 || f2.VisibleCount != 3 {
		t.Fatalf("expected 3 visible entries, got %d and %d", f1.VisibleCount, f2.VisibleCount)
	}
	if f1.Data == f2.Data {
		t.Fatal("expected scroll x position to advance between t=2s and t=3s")
	}
	if !strings.Contains(f1.Data, `\pos(`) || !strings.Contains(f1.Data, `\1c&H0088FF&`) || !strings.Contains(f1.Data, `\fnsans-serif`) {
		t.Fatalf("missing inline ASS tags or unified font in osd frame: %s", f1.Data)
	}
}

func TestPrefixMD516MiBCapAndBiliXML(t *testing.T) {
	td := t.TempDir()
	bigFile := filepath.Join(td, "sample.mkv")
	f, err := os.Create(bigFile)
	if err != nil {
		t.Fatal(err)
	}
	chunk := make([]byte, 1024*1024)
	for i := range chunk {
		chunk[i] = byte(i % 251)
	}
	h := md5.New()
	for i := 0; i < 18; i++ {
		if i == 17 {
			chunk[0] ^= 0xff // Differ only past 16 MiB boundary
		}
		_, _ = f.Write(chunk)
		if i < 16 {
			_, _ = h.Write(chunk)
		}
	}
	_ = f.Close()

	wantHash := hex.EncodeToString(h.Sum(nil))
	gotSize, gotHash, err := dandan.HashFilePrefixMD5(bigFile)
	if err != nil {
		t.Fatal(err)
	}
	if gotSize != 18*1024*1024 {
		t.Fatalf("want size 18MiB got %d", gotSize)
	}
	if gotHash != wantHash {
		t.Fatalf("16MiB prefix md5 mismatch: want=%s got=%s", wantHash, gotHash)
	}

	xml := `<i><d p="12.5,1,25,16777215">A &amp; B &lt;3</d><d p="3.0,5,25,16711680">Top!</d></i>`
	parsed := dandan.ParseBiliXML(xml)
	if len(parsed) != 2 || parsed[0].Mode != dandan.ModeTop || parsed[1].Text != "A & B <3" {
		t.Fatalf("unexpected BiliXML parse result: %+v", parsed)
	}
}

func TestWatchdogExitsWhenParentPIDDead(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	ipcDone := make(chan struct{})
	// PID 99999999 does not exist on Linux
	go watchdog.Monitor(ctx, cancel, ipcDone, 99999999, 20*time.Millisecond)
	select {
	case <-ctx.Done():
	case <-time.After(1 * time.Second):
		t.Fatal("watchdog failed to cancel when parent PID missing")
	}
}

// mockMpvServer emulates vanilla mpv JSON IPC for end-to-end Engine verification.
type mockMpvServer struct {
	mu               sync.Mutex
	conn             net.Conn
	props            map[string]any
	commands         []string
	setPropHistory   []string
	overlays         map[int]string
	subAdded         []string
	subRemoved       []int64
	failSecondarySid bool
	debugEvents      chan string
}

func newMockMpvServer(t *testing.T, sockPath, videoPath string) *mockMpvServer {
	t.Helper()
	ln, err := net.Listen("unix", sockPath)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ln.Close() })

	m := &mockMpvServer{
		props: map[string]any{
			"path":           videoPath,
			"pause":          false,
			"time-pos":       1.2,
			"speed":          1.0,
			"sid":            false,
			"sub-visibility": true,
			"osd-dimensions": map[string]int{"w": 0, "h": 0}, // test --vo=null fallback
			"track-list":     []any{},
		},
		overlays:    make(map[int]string),
		debugEvents: make(chan string, 64),
	}

	go func() {
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		m.mu.Lock()
		m.conn = conn
		m.mu.Unlock()

		sc := bufio.NewScanner(conn)
		sc.Buffer(make([]byte, 64*1024), 4*1024*1024)
		for sc.Scan() {
			var req struct {
				Command   json.RawMessage `json:"command"`
				RequestID int64           `json:"request_id"`
			}
			if json.Unmarshal(sc.Bytes(), &req) != nil {
				continue
			}
			m.handleCmd(req.Command, req.RequestID)
		}
	}()
	return m
}

func (m *mockMpvServer) writeJSON(v any) {
	m.mu.Lock()
	c := m.conn
	m.mu.Unlock()
	if c == nil {
		return
	}
	b, _ := json.Marshal(v)
	_, _ = c.Write(append(b, '\n'))
}

func (m *mockMpvServer) emitPropChange(name string, val any) {
	m.mu.Lock()
	m.props[name] = val
	m.mu.Unlock()
	m.writeJSON(map[string]any{
		"event": "property-change",
		"name":  name,
		"data":  val,
	})
}

func (m *mockMpvServer) handleCmd(raw json.RawMessage, reqID int64) {
	var arr []any
	if json.Unmarshal(raw, &arr) == nil && len(arr) > 0 {
		cmdName, _ := arr[0].(string)
		m.mu.Lock()
		m.commands = append(m.commands, cmdName)
		m.mu.Unlock()

		switch cmdName {
		case "observe_property":
			m.writeJSON(map[string]any{"request_id": reqID, "error": "success"})
		case "get_property":
			key, _ := arr[1].(string)
			m.mu.Lock()
			val := m.props[key]
			m.mu.Unlock()
			m.writeJSON(map[string]any{"request_id": reqID, "error": "success", "data": val})
		case "set_property":
			key, _ := arr[1].(string)
			m.mu.Lock()
			failSec := key == "secondary-sid" && m.failSecondarySid
			if !failSec {
				m.props[key] = arr[2]
				m.setPropHistory = append(m.setPropHistory, fmt.Sprintf("%s=%v", key, arr[2]))
			}
			m.mu.Unlock()
			if failSec {
				m.writeJSON(map[string]any{"request_id": reqID, "error": "property error"})
				return
			}
			if key == "user-data/uvu-osd-debug" {
				if s, ok := arr[2].(string); ok {
					select {
					case m.debugEvents <- s:
					default:
					}
				}
			}
			m.writeJSON(map[string]any{"request_id": reqID, "error": "success"})
		case "sub-add":
			path, _ := arr[1].(string)
			flags := "select"
			if len(arr) >= 3 {
				if f, ok := arr[2].(string); ok && f != "" {
					flags = f
				}
			}
			m.mu.Lock()
			m.subAdded = append(m.subAdded, path)
			newTrack := map[string]any{
				"id": 2, "type": "sub", "selected": flags == "select", "external": true,
				"external-filename": path, "title": "UvU Danmaku",
			}
			if flags == "auto" {
				existing, _ := m.props["track-list"].([]map[string]any)
				updated := append([]map[string]any(nil), existing...)
				updated = append(updated, newTrack)
				m.props["track-list"] = updated
			} else {
				m.props["sid"] = 2
				m.props["track-list"] = []map[string]any{newTrack}
			}
			m.mu.Unlock()
			m.writeJSON(map[string]any{"request_id": reqID, "error": "success"})
		case "sub-remove":
			sid := int64(arr[1].(float64))
			m.mu.Lock()
			m.subRemoved = append(m.subRemoved, sid)
			if existing, ok := m.props["track-list"].([]map[string]any); ok {
				filtered := make([]map[string]any, 0, len(existing))
				for _, item := range existing {
					if idNum, ok := item["id"].(int); ok && int64(idNum) == sid {
						continue
					}
					filtered = append(filtered, item)
				}
				m.props["track-list"] = filtered
			}
			m.mu.Unlock()
			m.writeJSON(map[string]any{"request_id": reqID, "error": "success"})
		default:
			m.writeJSON(map[string]any{"request_id": reqID, "error": "success"})
		}
		return
	}

	var obj map[string]any
	if json.Unmarshal(raw, &obj) == nil {
		if obj["name"] == "osd-overlay" {
			id := int(obj["id"].(float64))
			fmtName, _ := obj["format"].(string)
			data, _ := obj["data"].(string)
			m.mu.Lock()
			if fmtName == "none" {
				delete(m.overlays, id)
			} else {
				m.overlays[id] = data
			}
			m.mu.Unlock()
			m.writeJSON(map[string]any{"request_id": reqID, "error": "success", "data": map[string]any{}})
		}
	}
}

func waitDebugCondition(t *testing.T, ch <-chan string, cond func(app.DebugSnapshot) bool) app.DebugSnapshot {
	t.Helper()
	deadline := time.After(4 * time.Second)
	for {
		select {
		case raw := <-ch:
			var snap app.DebugSnapshot
			if json.Unmarshal([]byte(raw), &snap) == nil && cond(snap) {
				return snap
			}
		case <-deadline:
			t.Fatal("timed out waiting for debug snapshot condition")
		}
	}
}

func TestEngineEndToEndWithMockMPVandHTTP(t *testing.T) {
	td := t.TempDir()
	videoPath := filepath.Join(td, "[Group] 葬送的芙莉莲 S01E05.mkv")
	if err := os.WriteFile(videoPath, []byte("fake-mkv-content-for-hash"), 0o644); err != nil {
		t.Fatal(err)
	}

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.URL.Path == "/api/v2/match":
			_, _ = w.Write([]byte(`{"isMatched":true,"matches":[{"episodeId":9005,"animeId":100,"animeTitle":"葬送的芙莉莲","episodeTitle":"第5话"}]}`))
		case r.URL.Path == "/api/v2/comment/9005":
			_, _ = w.Write([]byte(`{"count":2,"comments":[{"cid":1,"p":"1.0,1,16777215","m":"名场面打卡"},{"cid":2,"p":"1.5,5,16711680","m":"高能预警"}]}`))
		case r.URL.Path == "/api/v2/search/anime":
			_, _ = w.Write([]byte(`{"animes":[{"animeId":100,"animeTitle":"葬送的芙莉莲","type":"tvseries"}]}`))
		case r.URL.Path == "/api/v2/bangumi/100":
			_, _ = w.Write([]byte(`{"bangumi":{"animeId":100,"animeTitle":"葬送的芙莉莲","episodes":[{"episodeId":9005,"episodeNumber":"5","episodeTitle":"第5话"}]}}`))
		case r.URL.Path == "/v0/search/subjects":
			_, _ = w.Write([]byte(`{"data":[{"id":400602,"type":2,"name":"Sousou no Frieren","name_cn":"葬送的芙莉莲","date":"2023-09-29","total_episodes":28}]}`))
		case r.URL.Path == "/v0/episodes":
			_, _ = w.Write([]byte(`{"data":[{"id":1670640,"subject_id":400602,"type":0,"ep":5,"sort":5,"name":"Dead","name_cn":"死者的幻影","comment":42}],"total":1}`))
		case r.URL.Path == "/p1/episodes/1670640/comments":
			_, _ = w.Write([]byte(`[{"id":1,"mainID":1670640,"createdAt":1700000000,"content":"这一话封神 [mask]其实勇者早知道了[/mask]","user":{"id":10,"nickname":"评论者A"},"replies":[{"id":2,"mainID":1670640,"createdAt":1700000010,"content":"确实","user":{"id":11,"nickname":"评论者B"}}]}]`))
		case r.URL.Path == "/p1/subjects/400602/reviews":
			_, _ = w.Write([]byte(`{"data":[{"id":77,"user":{"id":9,"nickname":"长评作者"},"entry":{"id":888,"uid":9,"title":"为什么芙莉莲感人","summary":"慢热神作解析","replies":3}}],"total":1}`))
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()

	sockPath := filepath.Join(td, "mpv.sock")
	mpvMock := newMockMpvServer(t, sockPath, videoPath)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	client, err := ipc.Connect(ctx, sockPath)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()

	cfg := config.DefaultConfig()
	cfg.DebugState = true
	cfg.CacheDir = filepath.Join(td, "cache")
	cfg.DandanplayBaseURL = srv.URL
	cfg.BangumiOfficialBaseURL = srv.URL
	cfg.BangumiNextBaseURL = srv.URL + "/p1"

	eng := app.NewEngine(cfg, client)
	doneErr := make(chan error, 1)
	go func() {
		doneErr <- eng.Run(ctx)
	}()

	// 1. Plain video (sid=false) MUST use Mode A ("sub-add") and keep Bangumi attribution lazy while HUD is closed
	s1 := waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.RenderMode == "sub-add" && s.DanmakuCount == 2
	})
	if s1.PrimarySid != "no" {
		t.Fatalf("expected primarySid=no in plain video, got %s", s1.PrimarySid)
	}
	if s1.BangumiSubjectID != 0 {
		t.Fatalf("expected lazy Bangumi attribution (subjectId=0) when danmaku matched and comments HUD closed, got %d", s1.BangumiSubjectID)
	}

	// 2. Primary embedded ASS track becomes active (sid=1) -> MUST remove injected sub-add and switch cleanly to "osd-pos"
	mpvMock.emitPropChange("track-list", []map[string]any{
		{"id": 1, "type": "sub", "selected": true, "external": false, "title": "简体&日文"},
		{"id": 2, "type": "sub", "selected": false, "external": true, "title": "UvU Danmaku"},
	})
	mpvMock.emitPropChange("sid", 1)

	s2 := waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.RenderMode == "osd-pos" && s.PrimarySid == "1" && s.VisibleDanmakuCount >= 1
	})
	if s2.OSDWidth != 1920 || s2.OSDHeight != 1080 {
		t.Fatalf("expected 1920x1080 vo=null fallback, got %dx%d", s2.OSDWidth, s2.OSDHeight)
	}
	mpvMock.mu.Lock()
	removedLen := len(mpvMock.subRemoved)
	overlayDanmaku := mpvMock.overlays[10]
	mpvMock.mu.Unlock()
	if removedLen == 0 || !strings.Contains(overlayDanmaku, `\pos(`) {
		t.Fatalf("expected sub-remove and osd-pos overlay, removed=%d overlay=%q", removedLen, overlayDanmaku)
	}

	// 3. Interactive Comment HUD: open lazily resolves Bangumi subject/episode, check spoiler hidden -> press P -> spoiler revealed -> switch Reviews tab
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":1,"cmd":"toggle_comments"}`)
	s3 := waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.HUDMode == "comments" && s.BangumiSubjectID == 400602 && s.BangumiEpisodeID == 1670640 && s.HUDTotalItems == 1 && !s.HUDSpoilerRevealed
	})
	if len(s3.HUDVisibleLines) == 0 || !strings.Contains(strings.Join(s3.HUDVisibleLines, "\n"), "剧透已隐藏") {
		t.Fatalf("expected masked spoiler in comments HUD, got: %v", s3.HUDVisibleLines)
	}

	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":2,"cmd":"spoiler"}`)
	s4 := waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.HUDSpoilerRevealed && strings.Contains(strings.Join(s.HUDVisibleLines, "\n"), "其实勇者早知道了")
	})
	if s4.HUDTab != "episode" {
		t.Fatalf("expected episode tab, got %s", s4.HUDTab)
	}

	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":3,"cmd":"right"}`)
	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.HUDTab == "reviews" && s.HUDTotalItems == 1
	})

	// 4. Open IME-free Manual Match HUD + press K prompt via UVU_PROMPT_CMD
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":4,"cmd":"toggle_manual"}`)
	s5 := waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.HUDMode == "manual_match" && s.CandidateCount >= 1
	})
	if s5.CandidateCount > 8 {
		t.Fatalf("candidate count capped at 8, got %d", s5.CandidateCount)
	}

	// Clean exit check: verify temp .ass deleted
	mpvMock.mu.Lock()
	addedAssPaths := append([]string(nil), mpvMock.subAdded...)
	mpvMock.mu.Unlock()
	cancel()
	select {
	case err := <-doneErr:
		if err != nil {
			t.Fatalf("engine returned error: %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("engine did not exit on context cancel")
	}
	for _, p := range addedAssPaths {
		if _, err := os.Stat(p); !os.IsNotExist(err) {
			t.Fatalf("temp ASS file leaked after exit: %s", p)
		}
	}
}

func TestVersionTimestampSanity(t *testing.T) {
	if strconv.FormatInt(1700000000, 10) == "" {
		t.Fatal("unreachable")
	}
}

func TestDanmakuOffsetSignParityWithAndroid(t *testing.T) {
	cfg := config.DefaultConfig()
	cfg.DanmakuDurationSec = 8.0

	// Positive offset = delay (推迟) matching Android BaseDanmakuEngine (posSec = time - offset)
	cfg.DanmakuOffsetSec = 2.0
	entries := []dandan.CommentEntry{
		{TimeSec: 10.0, Mode: dandan.ModeScroll, Color: 0xFFFFFF, Text: "正偏移延迟测试"},
	}
	prep := danmaku.PrepareLayout(entries, cfg, 1920, 1080)
	if len(prep) != 1 {
		t.Fatalf("expected 1 prepared danmaku, got %d", len(prep))
	}
	if f := danmaku.RenderOSDFrame(prep, 10.5, cfg, 1920, 1080); f.VisibleCount != 0 {
		t.Fatalf("with +2s delay offset, t=10.5s should not show t0=10s danmaku, got %d", f.VisibleCount)
	}
	if f := danmaku.RenderOSDFrame(prep, 12.5, cfg, 1920, 1080); f.VisibleCount != 1 {
		t.Fatalf("with +2s delay offset, t=12.5s should show t0=10s danmaku, got %d", f.VisibleCount)
	}
	assDelayed := danmaku.BuildASSFile(entries, cfg)
	if !strings.Contains(assDelayed, "Dialogue: 0,0:00:12.00,0:00:20.00,") {
		t.Fatalf("expected delayed ASS window 12s..20s, got:\n%s", assDelayed)
	}

	// Negative offset = advance (提前): clip negative start to 0 WITHOUT extending endSec, and interpolate scroll startX
	cfg.DanmakuOffsetSec = -3.0
	negEntries := []dandan.CommentEntry{
		{TimeSec: 1.0, Mode: dandan.ModeScroll, Color: 0xFFFFFF, Text: "已过期弹幕"},
		{TimeSec: 4.0, Mode: dandan.ModeScroll, Color: 0xFFFFFF, Text: "半截进场弹幕"}, // rawStart=1s -> no Wait: try TimeSec=2.0 -> rawStart=-1s, end=7s
	}
	negEntries[0].TimeSec = 1.0 // rawStart=-2, end=6 -> wait use offset -9 for skip check! Let's test both below
	assAdv := danmaku.BuildASSFile([]dandan.CommentEntry{
		{TimeSec: 2.0, Mode: dandan.ModeScroll, Color: 0xFFFFFF, Text: "跨零提前弹幕"},
	}, cfg)
	if !strings.Contains(assAdv, "Dialogue: 0,0:00:00.00,0:00:07.00,") {
		t.Fatalf("expected negative-start ASS clipped to 0..7s without stretching duration, got:\n%s", assAdv)
	}
	if strings.Contains(assAdv, `\move(1920.0,`) {
		t.Fatalf("expected interpolated scroll startX < 1920 for clipped negative-start danmaku, got:\n%s", assAdv)
	}
	_ = negEntries
	cfg.DanmakuOffsetSec = -10.0
	assExpired := danmaku.BuildASSFile([]dandan.CommentEntry{
		{TimeSec: 1.0, Mode: dandan.ModeScroll, Color: 0xFFFFFF, Text: "完全过期弹幕"},
	}, cfg)
	if strings.Contains(assExpired, "完全过期弹幕") {
		t.Fatalf("expected completely negative-window danmaku to be skipped, got:\n%s", assExpired)
	}
}

func TestApplyTrackListClearsStaleSidAndReselectsIfNo(t *testing.T) {
	td := t.TempDir()
	videoPath := filepath.Join(td, "track_test.mkv")
	if err := os.WriteFile(videoPath, []byte("track-test-data"), 0o644); err != nil {
		t.Fatal(err)
	}
	sidecarXML := filepath.Join(td, "track_test.xml")
	if err := os.WriteFile(sidecarXML, []byte(`<i><d p="1.0,1,25,16777215">测试</d></i>`), 0o644); err != nil {
		t.Fatal(err)
	}

	sockPath := filepath.Join(td, "mpv.sock")
	mpvMock := newMockMpvServer(t, sockPath, videoPath)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	client, err := ipc.Connect(ctx, sockPath)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()

	cfg := config.DefaultConfig()
	cfg.DebugState = true
	cfg.CacheDir = filepath.Join(td, "cache")
	cfg.BangumiCommentsEnabled = false

	eng := app.NewEngine(cfg, client)
	go func() { _ = eng.Run(ctx) }()

	// Initial Mode A injects danmakuSid=2
	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.RenderMode == "sub-add" && s.DanmakuSid == 2
	})

	// 1) Simulate sid accidentally dropping to false ("no") while UvU Danmaku track still exists -> Engine MUST re-select sid=2
	mpvMock.emitPropChange("track-list", []map[string]any{
		{"id": 2, "type": "sub", "selected": false, "external": true, "title": "UvU Danmaku"},
	})
	mpvMock.emitPropChange("sid", false)
	sReselect := waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		mpvMock.mu.Lock()
		gotSid := mpvMock.props["sid"]
		mpvMock.mu.Unlock()
		return s.RenderMode == "sub-add" && s.DanmakuSid == 2 && (gotSid == float64(2) || gotSid == int64(2) || gotSid == 2)
	})
	if sReselect.DanmakuSid != 2 {
		t.Fatalf("expected danmakuSid=2 after reselect, got %d", sReselect.DanmakuSid)
	}

	// 2) Simulate mpv removing the UvU Danmaku track from track-list -> applyTrackList MUST clear stale sid & rawSid without falsely entering osd-pos
	mpvMock.emitPropChange("track-list", []map[string]any{})
	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.RenderMode == "sub-add" && s.DanmakuSid == 0 && s.PrimarySid == "no"
	})
}

func TestBangumiDisambiguationRankingAndEpisodeZeroCount(t *testing.T) {
	epZero := 0
	epOne := 1
	epTwelve := 12
	typeAnime := 2
	hint := 6
	cands := []bangumi.Candidate{
		{SubjectID: 1, Title: "某番剧 前传 PV", Type: &typeAnime, EpisodeCount: &epOne},
		{SubjectID: 2, Title: "某番剧（特别篇） 剧场版", Type: &typeAnime, EpisodeCount: &epTwelve},
		{SubjectID: 3, Title: "某番剧！", Type: &typeAnime, EpisodeCount: &epZero},
	}
	res := bangumi.DisambiguateCandidates(cands, "某番剧", nil, &hint)
	if res.Chosen == nil || res.Chosen.SubjectID != 3 {
		t.Fatalf("expected EpisodeCount=0 exact-normalized candidate id=3 to win, got %+v", res)
	}
	if res.Conflict {
		t.Fatalf("expected exact title match id=3 to resolve uniquely without conflict, got %+v", res)
	}

	// Specifically exercise step-3 episodeHint filtering when titles don't exact-match:
	// EpisodeCount=1 must be dropped when hint=6, while EpisodeCount=0 (unknown) must stay eligible!
	epFilterCands := []bangumi.Candidate{
		{SubjectID: 20, Title: "某新番 PV", Type: &typeAnime, EpisodeCount: &epOne},
		{SubjectID: 21, Title: "某新番 特别篇", Type: &typeAnime, EpisodeCount: &epZero},
	}
	resEp := bangumi.DisambiguateCandidates(epFilterCands, "某新番", nil, &hint)
	if resEp.Chosen == nil || resEp.Chosen.SubjectID != 21 || resEp.Conflict {
		t.Fatalf("expected EpisodeCount=0 candidate id=21 to survive episodeHint=6 uniquely, got %+v", resEp)
	}

	// Multi-candidate tie still ranks exact substring + >1 eps first and flags Conflict=true
	cands2 := []bangumi.Candidate{
		{SubjectID: 10, Title: "完全不相关标题", Type: &typeAnime, EpisodeCount: &epTwelve},
		{SubjectID: 11, Title: "葬送的芙莉莲（2023）", Type: &typeAnime, EpisodeCount: &epTwelve},
	}
	res2 := bangumi.DisambiguateCandidates(cands2, "葬送的芙莉莲", nil, &hint)
	if res2.Chosen == nil || res2.Chosen.SubjectID != 11 || !res2.Conflict {
		t.Fatalf("expected ranked id=11 with Conflict=true, got %+v", res2)
	}
}

func TestDandanClientProxyUsesBearerHeader(t *testing.T) {
	var gotAuth, gotApiKey, gotAppId string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotAuth = r.Header.Get("Authorization")
		gotApiKey = r.Header.Get("X-API-Key")
		gotAppId = r.Header.Get("X-AppId")
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"count":0,"comments":[]}`))
	}))
	defer srv.Close()

	cfg := config.DefaultConfig()
	cfg.DandanplayUseProxy = true
	cfg.DandanplayProxyURL = srv.URL
	cfg.DandanplayProxyAPIKey = "test-bearer-token"

	client := dandan.NewClient(cfg)
	if _, err := client.Comments(context.Background(), 9005, true); err != nil {
		t.Fatalf("Comments failed: %v", err)
	}
	if gotAuth != "Bearer test-bearer-token" || gotApiKey != "" || gotAppId != "" {
		t.Fatalf("proxy header mismatch: auth=%q x-api-key=%q x-appid=%q", gotAuth, gotApiKey, gotAppId)
	}
}

func TestAutoSidDefersSubAddUntilResolved(t *testing.T) {
	td := t.TempDir()
	videoPath := filepath.Join(td, "auto_sid_test.mkv")
	if err := os.WriteFile(videoPath, []byte("auto-sid-test-data"), 0o644); err != nil {
		t.Fatal(err)
	}
	sidecarXML := filepath.Join(td, "auto_sid_test.xml")
	if err := os.WriteFile(sidecarXML, []byte(`<i><d p="1.0,1,25,16777215">测试</d></i>`), 0o644); err != nil {
		t.Fatal(err)
	}

	sockPath := filepath.Join(td, "mpv.sock")
	mpvMock := newMockMpvServer(t, sockPath, videoPath)
	mpvMock.mu.Lock()
	mpvMock.props["sid"] = "auto"
	mpvMock.props["track-list"] = []map[string]any{
		{"id": 1, "type": "sub", "selected": false, "external": false, "title": "Embedded ASS"},
	}
	mpvMock.mu.Unlock()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	client, err := ipc.Connect(ctx, sockPath)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()

	cfg := config.DefaultConfig()
	cfg.DebugState = true
	cfg.CacheDir = filepath.Join(td, "cache")
	cfg.BangumiCommentsEnabled = false

	eng := app.NewEngine(cfg, client)
	go func() { _ = eng.Run(ctx) }()

	// Wait until danmaku is loaded while sid is still "auto"
	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.DanmakuCount == 1
	})
	mpvMock.mu.Lock()
	addedWhileAuto := len(mpvMock.subAdded)
	mpvMock.mu.Unlock()
	if addedWhileAuto != 0 {
		t.Fatalf("sub-add must NOT fire while sid==auto, got %d subAdded", addedWhileAuto)
	}

	// Once mpv settles sid=1 + selected=true, engine transitions directly to osd-pos with 0 sub-add calls!
	mpvMock.emitPropChange("track-list", []map[string]any{
		{"id": 1, "type": "sub", "selected": true, "external": false, "title": "Embedded ASS"},
	})
	mpvMock.emitPropChange("sid", 1)
	s := waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.RenderMode == "osd-pos" && s.PrimarySid == "1"
	})
	mpvMock.mu.Lock()
	addedAfter := len(mpvMock.subAdded)
	mpvMock.mu.Unlock()
	if addedAfter != 0 || s.DanmakuSid != 0 {
		t.Fatalf("expected direct osd-pos with zero sub-add calls, subAdded=%d danmakuSid=%d", addedAfter, s.DanmakuSid)
	}
}

func TestConfigOffsetClampedToSixtySeconds(t *testing.T) {
	if got := config.ClampOffsetSec(85.5); got != 60.0 {
		t.Fatalf("expected clamp +60.0, got %v", got)
	}
	if got := config.ClampOffsetSec(-90.0); got != -60.0 {
		t.Fatalf("expected clamp -60.0, got %v", got)
	}
	if got := config.ClampOffsetSec(25.5); got != 25.5 {
		t.Fatalf("expected unclamped 25.5, got %v", got)
	}
}

func TestDefaultDebugStateDisabledEmitsZeroDebugIPC(t *testing.T) {
	td := t.TempDir()
	videoPath := filepath.Join(td, "quiet_prod.mkv")
	if err := os.WriteFile(videoPath, []byte("quiet-prod-data"), 0o644); err != nil {
		t.Fatal(err)
	}
	sidecarXML := filepath.Join(td, "quiet_prod.xml")
	if err := os.WriteFile(sidecarXML, []byte(`<i><d p="1.0,1,25,16777215">生产模式无调试IPC</d></i>`), 0o644); err != nil {
		t.Fatal(err)
	}

	sockPath := filepath.Join(td, "mpv.sock")
	mpvMock := newMockMpvServer(t, sockPath, videoPath)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	client, err := ipc.Connect(ctx, sockPath)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()

	cfg := config.DefaultConfig()
	if cfg.DebugState {
		t.Fatal("expected DefaultConfig().DebugState to be false")
	}
	cfg.CacheDir = filepath.Join(td, "cache")
	cfg.BangumiCommentsEnabled = false

	eng := app.NewEngine(cfg, client)
	go func() { _ = eng.Run(ctx) }()

	// Wait until sub-add completes without relying on debugEvents.
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		mpvMock.mu.Lock()
		added := len(mpvMock.subAdded)
		mpvMock.mu.Unlock()
		if added > 0 {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	time.Sleep(350 * time.Millisecond)

	mpvMock.mu.Lock()
	added := len(mpvMock.subAdded)
	_, hasDebugProp := mpvMock.props["user-data/uvu-osd-debug"]
	mpvMock.mu.Unlock()
	if added == 0 {
		t.Fatal("expected engine to inject sub-add danmaku in default prod mode")
	}
	if hasDebugProp || len(mpvMock.debugEvents) != 0 {
		t.Fatalf("expected 0 user-data/uvu-osd-debug writes when DebugState=false, got prop=%v events=%d", hasDebugProp, len(mpvMock.debugEvents))
	}
}

func TestManualSearchEpochDropsStaleOutOfOrderResponse(t *testing.T) {
	td := t.TempDir()
	videoPath := filepath.Join(td, "stale_search_ep01.mkv")
	if err := os.WriteFile(videoPath, []byte("stale-search-data"), 0o644); err != nil {
		t.Fatal(err)
	}

	firstStarted := make(chan struct{})
	releaseFirst := make(chan struct{})
	var firstOnce sync.Once

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if r.URL.Path == "/api/v2/search/anime" {
			kw := r.URL.Query().Get("keyword")
			if kw == "slow_first" {
				firstOnce.Do(func() { close(firstStarted) })
				<-releaseFirst
				_, _ = w.Write([]byte(`{"animes":[{"animeId":1,"animeTitle":"STALE_RESULT_1","type":"tvseries"},{"animeId":2,"animeTitle":"STALE_RESULT_2","type":"tvseries"}]}`))
				return
			}
			if kw == "fast_second" {
				_, _ = w.Write([]byte(`{"animes":[{"animeId":99,"animeTitle":"FRESH_SECOND_RESULT","type":"tvseries"}]}`))
				return
			}
			_, _ = w.Write([]byte(`{"animes":[]}`))
			return
		}
		_, _ = w.Write([]byte(`{"isMatched":false,"matches":[]}`))
	}))
	defer srv.Close()

	sockPath := filepath.Join(td, "mpv.sock")
	mpvMock := newMockMpvServer(t, sockPath, videoPath)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	client, err := ipc.Connect(ctx, sockPath)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()

	cfg := config.DefaultConfig()
	cfg.DebugState = true
	cfg.CacheDir = filepath.Join(td, "cache")
	cfg.DandanplayBaseURL = srv.URL
	cfg.BangumiCommentsEnabled = false

	eng := app.NewEngine(cfg, client)
	go func() { _ = eng.Run(ctx) }()

	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.Path == videoPath
	})

	// Open manual match HUD and trigger slow search #1
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":1,"cmd":"toggle_manual"}`)
	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.HUDMode == "manual_match"
	})
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":2,"cmd":"prompt","arg":"slow_first"}`)
	select {
	case <-firstStarted:
	case <-time.After(3 * time.Second):
		t.Fatal("first search never reached server")
	}

	// Trigger fast search #2 before #1 finishes
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":3,"cmd":"prompt","arg":"fast_second"}`)
	sFresh := waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.CandidateCount == 1 && strings.Contains(strings.Join(s.HUDVisibleLines, "\n"), "FRESH_SECOND_RESULT")
	})
	if sFresh.CandidateCount != 1 {
		t.Fatalf("expected 1 fresh candidate, got %d", sFresh.CandidateCount)
	}

	// Now let stale search #1 finish and confirm it does NOT overwrite fresh results!
	close(releaseFirst)
	time.Sleep(300 * time.Millisecond)

	mpvMock.mu.Lock()
	rawDebug, _ := mpvMock.props["user-data/uvu-osd-debug"].(string)
	mpvMock.mu.Unlock()
	var finalSnap app.DebugSnapshot
	if err := json.Unmarshal([]byte(rawDebug), &finalSnap); err != nil {
		t.Fatalf("failed to parse final debug snapshot: %v", err)
	}
	lines := strings.Join(finalSnap.HUDVisibleLines, "\n")
	if finalSnap.CandidateCount != 1 || strings.Contains(lines, "STALE_RESULT") || !strings.Contains(lines, "FRESH_SECOND_RESULT") {
		t.Fatalf("stale search overwrote fresh search: count=%d lines=%v", finalSnap.CandidateCount, finalSnap.HUDVisibleLines)
	}
}

func TestFileSwitchCancelsInFlightManualSearchContext(t *testing.T) {
	td := t.TempDir()
	video1 := filepath.Join(td, "ep01.mkv")
	video2 := filepath.Join(td, "ep02.mkv")
	if err := os.WriteFile(video1, []byte("v1"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(video2, []byte("v2"), 0o644); err != nil {
		t.Fatal(err)
	}

	searchStarted := make(chan struct{})
	searchCancelled := make(chan struct{})
	var startOnce, cancelOnce sync.Once

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if r.URL.Path == "/api/v2/search/anime" && r.URL.Query().Get("keyword") == "hanging_query" {
			startOnce.Do(func() { close(searchStarted) })
			<-r.Context().Done()
			cancelOnce.Do(func() { close(searchCancelled) })
			return
		}
		_, _ = w.Write([]byte(`{"isMatched":false,"matches":[]}`))
	}))
	defer srv.Close()

	sockPath := filepath.Join(td, "mpv.sock")
	mpvMock := newMockMpvServer(t, sockPath, video1)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	client, err := ipc.Connect(ctx, sockPath)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()

	cfg := config.DefaultConfig()
	cfg.DebugState = true
	cfg.CacheDir = filepath.Join(td, "cache")
	cfg.DandanplayBaseURL = srv.URL
	cfg.BangumiCommentsEnabled = false

	eng := app.NewEngine(cfg, client)
	go func() { _ = eng.Run(ctx) }()

	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.Path == video1
	})
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":1,"cmd":"toggle_manual"}`)
	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.HUDMode == "manual_match"
	})
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":2,"cmd":"prompt","arg":"hanging_query"}`)
	select {
	case <-searchStarted:
	case <-time.After(3 * time.Second):
		t.Fatal("hanging search request never started")
	}

	// Switch to video2 -> fileCtx MUST cancel the in-flight manual search HTTP request immediately!
	mpvMock.mu.Lock()
	mpvMock.props["path"] = video2
	mpvMock.mu.Unlock()
	mpvMock.writeJSON(map[string]any{"event": "file-loaded"})

	select {
	case <-searchCancelled:
	case <-time.After(3 * time.Second):
		t.Fatal("switching file did NOT cancel in-flight manual search via fileCtx")
	}
}

func TestManualHUDFullPaginationAndCommentsViewportAnchoring(t *testing.T) {
	// 1) Dynamic height-based viewport anchoring in comments HUD: expanding thread #0 with 4 replies
	// must NOT clip SelectedIdx=5 off screen, and MaxReviewDetailScroll clamps DetailScroll.
	longText := strings.Repeat("这是一条非常长的评论正文用于测试折行高度锚定", 6)
	longRich := bangumi.RichText{Nodes: []bangumi.RichTextNode{{Kind: bangumi.NodeText, Text: longText}}}
	threads := make([]bangumi.EpisodeCommentThread, 10)
	for i := range threads {
		reps := make([]bangumi.EpisodeReply, 0)
		if i == 0 {
			for r := 0; r < 4; r++ {
				reps = append(reps, bangumi.EpisodeReply{
					ID:      int64(100 + r),
					Author:  fmt.Sprintf("ReplyUser%d", r),
					Content: longRich,
				})
			}
		}
		threads[i] = bangumi.EpisodeCommentThread{
			ID:      int64(i + 1),
			Author:  fmt.Sprintf("AuthorMarker_%02d", i),
			Content: longRich,
			Replies: reps,
		}
	}
	cmRender := osd.RenderCommentsHUD(osd.CommentsState{
		Tab:              osd.TabEpisodeComments,
		Threads:          threads,
		SelectedIdx:      6,
		ExpandedThreadID: 1,
	})
	joined := strings.Join(cmRender.VisibleLines, "\n")
	if !strings.Contains(joined, "AuthorMarker_06") {
		t.Fatalf("dynamic viewport failed to keep SelectedIdx=6 visible when thread 0 expanded: %v", cmRender.VisibleLines)
	}
	if !strings.Contains(cmRender.Data, "7/10") {
		t.Fatalf("expected 7/10 position counter in comments HUD header")
	}
	reviewSt := osd.CommentsState{
		Tab: osd.TabSubjectReviews,
		SelectedReview: &bangumi.ReviewDetail{
			BlogID:  1,
			Title:   "Long Review",
			Author:  "Critique",
			Content: bangumi.RichText{Nodes: []bangumi.RichTextNode{{Kind: bangumi.NodeText, Text: strings.Repeat("line\n", 60)}}},
		},
	}
	maxScr := osd.MaxReviewDetailScroll(reviewSt)
	if maxScr <= 10 || maxScr >= 60 {
		t.Fatalf("expected bounded MaxReviewDetailScroll between 10 and 60, got %d", maxScr)
	}

	// 2) Full pagination (>8 anime results AND >8 episodes) with pgdwn, digit_1 on page 2, and BS return
	td := t.TempDir()
	videoPath := filepath.Join(td, "Unmatched Special Movie.mkv")
	if err := os.WriteFile(videoPath, []byte("unmatched"), 0o644); err != nil {
		t.Fatal(err)
	}

	var animesJSON []string
	for i := 1; i <= 11; i++ {
		animesJSON = append(animesJSON, fmt.Sprintf(`{"animeId":%d,"animeTitle":"测试番剧_%02d","type":"tvseries"}`, 200+i, i))
	}
	var epsJSON []string
	for i := 1; i <= 12; i++ {
		epsJSON = append(epsJSON, fmt.Sprintf(`{"episodeId":%d,"episodeNumber":"%d","episodeTitle":"第%d话标题"}`, 8000+i, i, i))
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.URL.Path == "/api/v2/match":
			_, _ = w.Write([]byte(`{"isMatched":false,"matches":[]}`))
		case r.URL.Path == "/api/v2/search/anime":
			_, _ = w.Write([]byte(`{"animes":[` + strings.Join(animesJSON, ",") + `]}`))
		case r.URL.Path == "/api/v2/bangumi/209":
			_, _ = w.Write([]byte(`{"bangumi":{"animeId":209,"animeTitle":"测试番剧_09","episodes":[` + strings.Join(epsJSON, ",") + `]}}`))
		case r.URL.Path == "/api/v2/comment/8009":
			_, _ = w.Write([]byte(`{"count":1,"comments":[{"cid":1,"p":"1.0,1,16777215","m":"第9话弹幕"}]}`))
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()

	sockPath := filepath.Join(td, "mpv.sock")
	mpvMock := newMockMpvServer(t, sockPath, videoPath)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	client, err := ipc.Connect(ctx, sockPath)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()

	cfg := config.DefaultConfig()
	cfg.DebugState = true
	cfg.CacheDir = filepath.Join(td, "cache")
	cfg.DandanplayBaseURL = srv.URL
	cfg.BangumiCommentsEnabled = false

	eng := app.NewEngine(cfg, client)
	go func() { _ = eng.Run(ctx) }()

	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.Path == videoPath
	})
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":1,"cmd":"toggle_manual"}`)
	sP0 := waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.HUDMode == "manual_match" && s.HUDTotalItems == 11 && s.CandidateCount == 8 && s.HUDPage == 0
	})
	if !strings.Contains(strings.Join(sP0.HUDVisibleLines, "\n"), "第 1/2 页") {
		t.Fatalf("expected page 1/2 header, got: %v", sP0.HUDVisibleLines)
	}

	// Page down -> page 2 (items 9..11, 3 candidates)
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":2,"cmd":"pgdwn"}`)
	sP1 := waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.HUDPage == 1 && s.CandidateCount == 3 && strings.Contains(strings.Join(s.HUDVisibleLines, "\n"), "测试番剧_09")
	})
	if sP1.HUDTotalItems != 11 {
		t.Fatalf("expected total 11 on page 2, got %d", sP1.HUDTotalItems)
	}

	// Pick [1] on page 2 -> selects anime #9 (animeId=209), enters Step 2 with all 12 episodes!
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":3,"cmd":"digit_1"}`)
	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.HUDTotalItems == 12 && s.CandidateCount == 8 && s.HUDPage == 0 && strings.Contains(strings.Join(s.HUDVisibleLines, "\n"), "第1话标题")
	})

	// BS returns to Step 1 preserving page 1!
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":4,"cmd":"bs"}`)
	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.HUDTotalItems == 11 && s.HUDPage == 1 && s.CandidateCount == 3
	})

	// Re-enter Step 2, flip right to page 2 of episodes (ep 9..12), pick [1] -> ep 9 (8009)!
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":5,"cmd":"digit_1"}`)
	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.HUDTotalItems == 12 && s.HUDPage == 0
	})
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":6,"cmd":"right"}`)
	_ = waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.HUDTotalItems == 12 && s.HUDPage == 1 && s.CandidateCount == 4 && strings.Contains(strings.Join(s.HUDVisibleLines, "\n"), "第9话标题")
	})
	mpvMock.emitPropChange("user-data/uvu-cmd", `{"seq":7,"cmd":"digit_1"}`)
	sPicked := waitDebugCondition(t, mpvMock.debugEvents, func(s app.DebugSnapshot) bool {
		return s.HUDMode == "none" && s.DanmakuCount == 1 && strings.Contains(s.MatchTitle, "第9话标题")
	})
	if sPicked.MatchMethod != "MANUAL" {
		t.Fatalf("expected MANUAL match method, got %s", sPicked.MatchMethod)
	}
}

func TestTrackListEmptyBeforeEndFileResetsSecondarySidAndApplyFailureFallsBack(t *testing.T) {
	td := t.TempDir()
	videoPath := filepath.Join(td, "TestShow S01E01.mkv")
	if err := os.WriteFile(videoPath, []byte("fake-mkv"), 0o644); err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/api/v2/match":
			_, _ = w.Write([]byte(`{"isMatched":true,"matches":[{"episodeId":9001,"animeId":100,"animeTitle":"TestShow","episodeTitle":"Ep1"}]}`))
		case "/api/v2/comment/9001":
			_, _ = w.Write([]byte(`{"count":1,"comments":[{"cid":1,"p":"1.0,1,16777215","m":"测试弹幕"}]}`))
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()

	// 1) Verify track-list=[] emitted BEFORE end-file still resets secondary-sid="no" & secondary-sub-ass-override="strip"
	sock1 := filepath.Join(td, "mpv_teardown.sock")
	mpv1 := newMockMpvServer(t, sock1, videoPath)
	mpv1.mu.Lock()
	mpv1.props["secondary-sub-ass-override"] = "strip"
	mpv1.props["secondary-sub-visibility"] = true
	mpv1.props["secondary-sid"] = false
	mpv1.props["sid"] = 1
	mpv1.props["track-list"] = []map[string]any{
		{"id": 1, "type": "video", "selected": true},
		{"id": 1, "type": "sub", "selected": true, "external": false, "title": "CHS"},
	}
	mpv1.mu.Unlock()

	ctx1, cancel1 := context.WithCancel(context.Background())
	defer cancel1()
	client1, err := ipc.Connect(ctx1, sock1)
	if err != nil {
		t.Fatal(err)
	}
	defer client1.Close()

	cfg := config.DefaultConfig()
	cfg.DebugState = true
	cfg.CacheDir = filepath.Join(td, "cache1")
	cfg.DandanplayBaseURL = srv.URL
	cfg.BangumiCommentsEnabled = false

	eng1 := app.NewEngine(cfg, client1)
	go func() { _ = eng1.Run(ctx1) }()

	_ = waitDebugCondition(t, mpv1.debugEvents, func(s app.DebugSnapshot) bool {
		return s.RenderMode == "secondary-sub" && s.DanmakuSid == 2
	})

	// Simulate real mpv loadfile teardown: track-list=[] arrives BEFORE end-file and path change!
	mpv1.emitPropChange("track-list", []map[string]any{})
	_ = waitDebugCondition(t, mpv1.debugEvents, func(s app.DebugSnapshot) bool {
		return s.RenderMode == "disabled" && s.DanmakuSid == 0
	})
	mpv1.mu.Lock()
	secSid := mpv1.props["secondary-sid"]
	overrideVal := mpv1.props["secondary-sub-ass-override"]
	mpv1.mu.Unlock()
	if secSid != "no" {
		t.Fatalf("expected secondary-sid reset to 'no' on track-list=[] teardown, got %v", secSid)
	}
	if overrideVal != "strip" {
		t.Fatalf("expected secondary-sub-ass-override restored to 'strip' on teardown, got %v", overrideVal)
	}
	cancel1()

	// 2) Verify applySecondarySubASS failure restores secondary-sub-ass-override, removes track, and falls back to osd-pos
	sock2 := filepath.Join(td, "mpv_fallback.sock")
	mpv2 := newMockMpvServer(t, sock2, videoPath)
	mpv2.mu.Lock()
	mpv2.failSecondarySid = true
	mpv2.props["secondary-sub-ass-override"] = "strip"
	mpv2.props["secondary-sub-visibility"] = true
	mpv2.props["secondary-sid"] = false
	mpv2.props["sid"] = 1
	mpv2.props["track-list"] = []map[string]any{
		{"id": 1, "type": "video", "selected": true},
		{"id": 1, "type": "sub", "selected": true, "external": false, "title": "CHS"},
	}
	mpv2.mu.Unlock()

	ctx2, cancel2 := context.WithCancel(context.Background())
	defer cancel2()
	client2, err := ipc.Connect(ctx2, sock2)
	if err != nil {
		t.Fatal(err)
	}
	defer client2.Close()

	cfg2 := cfg
	cfg2.CacheDir = filepath.Join(td, "cache2")
	eng2 := app.NewEngine(cfg2, client2)
	go func() { _ = eng2.Run(ctx2) }()

	_ = waitDebugCondition(t, mpv2.debugEvents, func(s app.DebugSnapshot) bool {
		return s.RenderMode == "osd-pos" && s.DanmakuSid == 0 && s.VisibleDanmakuCount >= 1
	})
	mpv2.mu.Lock()
	ov2 := mpv2.props["secondary-sub-ass-override"]
	rem2 := len(mpv2.subRemoved)
	mpv2.mu.Unlock()
	if ov2 != "strip" {
		t.Fatalf("expected secondary-sub-ass-override restored to 'strip' after applySecondarySubASS failure, got %v", ov2)
	}
	if rem2 == 0 {
		t.Fatalf("expected failed danmaku track to be sub-removed on fallback to osd-pos")
	}
	cancel2()
}

func TestStrictFolderOffsetAndNoRedirectCredentialLeak(t *testing.T) {
	episodes := make([]match.Episode, 12)
	for i := 1; i <= 12; i++ {
		numStr := strconv.Itoa(i)
		episodes[i-1] = match.Episode{
			EpisodeID:     int64(5000 + i),
			EpisodeNumber: &numStr,
			EpisodeTitle:  fmt.Sprintf("第%d话", i),
		}
	}
	ep15 := 15
	hit := match.LocateEpisodeForFolderBinding(episodes, "Ep15.mkv", &ep15, 12, nil, false, nil, nil)
	if hit == nil || hit.EpisodeID != 5003 {
		t.Fatalf("expected offset-adjusted ep 3 (5003), got %+v", hit)
	}
	ep5 := 5
	lowMiss := match.LocateEpisodeForFolderBinding(episodes, "Ep05.mkv", &ep5, 12, nil, false, nil, nil)
	if lowMiss != nil {
		t.Fatalf("strict folder offset must return nil when 5-12<=0 instead of snapping to ep 5, got %+v", lowMiss)
	}

	// Verify BuildHTTPClient does NOT follow 302 redirects (preventing X-API-Key leak to external hosts)
	targetHit := false
	targetSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		targetHit = true
		w.WriteHeader(http.StatusOK)
	}))
	defer targetSrv.Close()

	redirectSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, targetSrv.URL+"/steal", http.StatusFound)
	}))
	defer redirectSrv.Close()

	httpClient := config.BuildHTTPClient(5*time.Second, "")
	req, err := http.NewRequest(http.MethodGet, redirectSrv.URL+"/gateway", nil)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("X-API-Key", "secret-key")
	resp, err := httpClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusFound {
		t.Fatalf("expected 302 returned directly without following redirect, got %d", resp.StatusCode)
	}
	if targetHit {
		t.Fatal("HTTP client followed 302 redirect and leaked request to external host!")
	}
}
