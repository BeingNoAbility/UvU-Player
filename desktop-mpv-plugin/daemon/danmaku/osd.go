package danmaku

import (
	"fmt"
	"sort"
	"strings"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/config"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/dandan"
)

const MaxOSDLinesPerFrame = 200

type OSDFrame struct {
	Data         string
	ResX         int
	ResY         int
	VisibleCount int
}

// RenderOSDFrame renders real-time frame-interpolated `\pos(x,y)` ASS events for `osd-overlay("ass-events")`
// Mode B. Used on mpv 0.37, when user occupies secondary-sid, or when subtitle visibility hides sub tracks.
// If canvasW/canvasH <= 0 (e.g. mpv --vo=null headless runs), falls back cleanly to 1920x1080.
func RenderOSDFrame(prepared []PreparedDanmaku, videoTimeSec float64, cfg config.Config, canvasW, canvasH int) OSDFrame {
	if canvasW <= 0 || canvasH <= 0 {
		canvasW = CanonicalPlayResX
		canvasH = CanonicalPlayResY
	}
	if !cfg.DanmakuEnabled || len(prepared) == 0 {
		return OSDFrame{ResX: canvasW, ResY: canvasH}
	}

	effectiveTime := videoTimeSec - cfg.DanmakuOffsetSec
	alphaHex := OpacityToASSAlpha(cfg.DanmakuOpacity)
	boldVal := 0
	if cfg.DanmakuBold {
		boldVal = 1
	}
	outline := cfg.DanmakuStrokeWidth * (float64(canvasH) / float64(CanonicalPlayResY))
	if outline < 0 {
		outline = 0
	}

	// Binary search upper bound where TimeSec > effectiveTime, scanning backward a bounded window.
	endIdx := sort.Search(len(prepared), func(i int) bool {
		return prepared[i].Entry.TimeSec > effectiveTime
	})

	maxWindowSec := cfg.DanmakuDurationSec
	if maxWindowSec < 6.0 {
		maxWindowSec = 6.0
	}
	startThreshold := effectiveTime - maxWindowSec - 0.5

	var lines []string
	for i := endIdx - 1; i >= 0; i-- {
		dm := prepared[i]
		if dm.Entry.TimeSec < startThreshold {
			break
		}
		elapsed := effectiveTime - dm.Entry.TimeSec
		if elapsed < 0 || elapsed > dm.DurationSec {
			continue
		}
		if dm.Entry.Mode == dandan.ModeScroll && !cfg.DanmakuShowScroll {
			continue
		}
		if dm.Entry.Mode == dandan.ModeTop && !cfg.DanmakuShowTop {
			continue
		}
		if dm.Entry.Mode == dandan.ModeBottom && !cfg.DanmakuShowBottom {
			continue
		}

		var x float64
		align := 7
		switch dm.Entry.Mode {
		case dandan.ModeTop, dandan.ModeBottom:
			align = 8
			x = float64(canvasW) / 2.0
		default:
			progress := elapsed / dm.DurationSec
			x = float64(canvasW) - progress*(float64(canvasW)+dm.EstWidth)
			if x+dm.EstWidth < -20 || x > float64(canvasW)+20 {
				continue
			}
		}

		line := fmt.Sprintf(
			`{\an%d\pos(%.1f,%.1f)\fn%s\fs%.0f\b%d\bord%.1f\shad0.8\1c&H%s&\1a&H%02X&\3c&H000000&\3a&H%02X&}%s`,
			align, x, dm.Y, DefaultASSFontName, dm.FontSize, boldVal, outline, dm.ASSColorBGR, alphaHex, alphaHex, dm.EscapedText,
		)
		lines = append(lines, line)
		if len(lines) >= MaxOSDLinesPerFrame {
			break
		}
	}

	// Preserve chronological drawing order (oldest at top/back).
	for l, r := 0, len(lines)-1; l < r; l, r = l+1, r-1 {
		lines[l], lines[r] = lines[r], lines[l]
	}

	return OSDFrame{
		Data:         strings.Join(lines, "\n"),
		ResX:         canvasW,
		ResY:         canvasH,
		VisibleCount: len(lines),
	}
}
