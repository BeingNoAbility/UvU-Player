package danmaku

import (
	"fmt"
	"math"
	"strings"
	"unicode/utf8"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/config"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/dandan"
)

const (
	CanonicalPlayResX  = 1920
	CanonicalPlayResY  = 1080
	DefaultASSFontName = "sans-serif"
	assWordJoiner      = "\u2060"
)

type PreparedDanmaku struct {
	Entry       dandan.CommentEntry
	Lane        int
	Y           float64
	EstWidth    float64
	DurationSec float64
	Speed       float64
	FontSize    float64
	ASSColorBGR string
	EscapedText string
}

// EstimateTextWidth approximates screen pixels on a canonical canvas width with CJK vs ASCII weighting.
func EstimateTextWidth(text string, fontSize float64) float64 {
	var units float64
	for _, r := range text {
		if r > 0x7f {
			units += 1.05
		} else if r == ' ' {
			units += 0.35
		} else {
			units += 0.58
		}
	}
	if units < 1 {
		units = 1
	}
	return units*fontSize + fontSize*0.6
}

func RGBIntToASSBGR(color int) string {
	r := (color >> 16) & 0xff
	g := (color >> 8) & 0xff
	b := color & 0xff
	if color <= 0 {
		r, g, b = 255, 255, 255
	}
	return fmt.Sprintf("%02X%02X%02X", b, g, r)
}

// OpacityToASSAlpha converts 0..1 opacity (1=opaque, 0=invisible) to ASS 00..FF alpha byte (00=opaque, FF=transparent).
func OpacityToASSAlpha(opacity float64) int {
	if opacity <= 0 {
		return 255
	}
	if opacity >= 1 {
		return 0
	}
	return int(math.Round((1.0 - opacity) * 255.0))
}

// EscapeASSText escapes libass control sequences without corrupting kaomoji like `\_(ツ)_/`
// or injecting CJK-tofu characters: U+2060 (WORD JOINER) is inserted ONLY after `\` when followed
// by `N`, `n`, `h`, `{`, `}` or end-of-string.
func EscapeASSText(s string) string {
	trimmed := strings.TrimSpace(s)
	if trimmed == "" {
		return ""
	}
	var b strings.Builder
	b.Grow(len(trimmed))
	for i := 0; i < len(trimmed); {
		r, size := utf8.DecodeRuneInString(trimmed[i:])
		switch r {
		case '\r', '\n':
			b.WriteByte(' ')
		case '{':
			b.WriteString(`\{`)
		case '}':
			b.WriteString(`\}`)
		case '\\':
			b.WriteByte('\\')
			nextIdx := i + size
			if nextIdx >= len(trimmed) {
				b.WriteString(assWordJoiner)
			} else {
				nextRune, _ := utf8.DecodeRuneInString(trimmed[nextIdx:])
				if nextRune == 'N' || nextRune == 'n' || nextRune == 'h' || nextRune == '{' || nextRune == '}' {
					b.WriteString(assWordJoiner)
				}
			}
		default:
			b.WriteRune(r)
		}
		i += size
	}
	return strings.TrimSpace(b.String())
}

// PrepareLayout runs shared preprocessing (filters + anchored 5s duplicate merge) and
// precomputes deterministic collision-free & overtake-free lanes inside the top 78% safe region
// so primary bottom subtitles remain unobstructed.
func PrepareLayout(entries []dandan.CommentEntry, cfg config.Config, canvasW, canvasH int) []PreparedDanmaku {
	if canvasW <= 0 || canvasH <= 0 {
		canvasW = CanonicalPlayResX
		canvasH = CanonicalPlayResY
	}
	sorted := PreprocessEntries(entries, PreprocessOptionsFromConfig(cfg))
	if len(sorted) == 0 {
		return nil
	}

	scale := float64(canvasH) / float64(CanonicalPlayResY)
	fontSize := math.Max(16.0, cfg.DanmakuFontSize*scale)
	lineHeight := fontSize * 1.32
	topMargin := math.Max(12.0, 20.0*scale)
	safeMaxY := float64(canvasH) * 0.78
	availableLanes := int(math.Floor((safeMaxY - topMargin) / lineHeight))
	if availableLanes < 1 {
		availableLanes = 1
	}
	maxLines := cfg.DanmakuMaxLines
	if maxLines <= 0 || maxLines > availableLanes {
		maxLines = availableLanes
	}

	scrollAlloc := NewScrollLaneAllocator(maxLines)
	topAlloc := NewFixedLaneAllocator(maxLines)
	bottomLanes := maxLines / 2
	if bottomLanes < 1 {
		bottomLanes = 1
	}
	bottomAlloc := NewFixedLaneAllocator(bottomLanes)

	scrollDuration := cfg.DanmakuDurationSec
	if scrollDuration <= 0 {
		scrollDuration = 8.0
	}
	fixedDuration := math.Min(5.0, math.Max(3.5, scrollDuration*0.6))

	out := make([]PreparedDanmaku, 0, len(sorted))
	for _, e := range sorted {
		clean := EscapeASSText(e.Text)
		if clean == "" {
			continue
		}
		t := e.TimeSec
		if t < 0 {
			t = 0
		}
		dmWidth := EstimateTextWidth(e.Text, fontSize)
		var lane int
		var y float64
		var dur float64
		var speed float64
		switch e.Mode {
		case dandan.ModeTop:
			lane = topAlloc.Allocate(t, fixedDuration)
			if lane < 0 {
				continue
			}
			y = topMargin + float64(lane)*lineHeight
			dur = fixedDuration
		case dandan.ModeBottom:
			lane = bottomAlloc.Allocate(t, fixedDuration)
			if lane < 0 {
				continue
			}
			// Stacked from bottom of the 78% safe zone upward, avoiding primary subtitle 22% area
			y = safeMaxY - float64(lane+1)*lineHeight
			if y < topMargin {
				y = topMargin
			}
			dur = fixedDuration
		default:
			dur = scrollDuration
			speed = (float64(canvasW) + dmWidth) / dur
			lane = scrollAlloc.AllocateWithCanvas(t, float32(dmWidth+36.0*scale), float32(speed), float64(canvasW))
			if lane < 0 {
				continue
			}
			y = topMargin + float64(lane)*lineHeight
		}
		out = append(out, PreparedDanmaku{
			Entry:       dandan.CommentEntry{TimeSec: t, Mode: e.Mode, Color: e.Color, Text: e.Text, FontSize: e.FontSize, Source: e.Source},
			Lane:        lane,
			Y:           y,
			EstWidth:    dmWidth,
			DurationSec: dur,
			Speed:       speed,
			FontSize:    fontSize,
			ASSColorBGR: RGBIntToASSBGR(e.Color),
			EscapedText: clean,
		})
	}
	return out
}

func formatASSTime(sec float64) string {
	if sec < 0 {
		sec = 0
	}
	totalCs := int64(math.Round(sec * 100.0))
	cs := totalCs % 100
	totalSec := totalCs / 100
	s := totalSec % 60
	totalMin := totalSec / 60
	m := totalMin % 60
	h := totalMin / 60
	return fmt.Sprintf("%d:%02d:%02d.%02d", h, m, s, cs)
}

// BuildASSFile builds a standalone .ass document for Mode A (`sub-add`) and Mode S (`secondary-sub`).
func BuildASSFile(entries []dandan.CommentEntry, cfg config.Config) string {
	prepared := PrepareLayout(entries, cfg, CanonicalPlayResX, CanonicalPlayResY)
	alphaHex := fmt.Sprintf("%02X", OpacityToASSAlpha(cfg.DanmakuOpacity))
	boldFlag := 0
	if cfg.DanmakuBold {
		boldFlag = -1
	}
	outline := cfg.DanmakuStrokeWidth
	if outline < 0 {
		outline = 0
	}

	var b strings.Builder
	b.Grow(len(prepared)*128 + 512)
	b.WriteString("[Script Info]\n")
	b.WriteString("Title: UvU Danmaku\n")
	b.WriteString("ScriptType: v4.00+\n")
	b.WriteString(fmt.Sprintf("PlayResX: %d\n", CanonicalPlayResX))
	b.WriteString(fmt.Sprintf("PlayResY: %d\n", CanonicalPlayResY))
	b.WriteString("ScaledBorderAndShadow: yes\n\n")
	b.WriteString("[V4+ Styles]\n")
	b.WriteString("Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n")
	b.WriteString(fmt.Sprintf(
		"Style: UvUDanmaku,%s,%.0f,&H%sFFFFFF,&H%sFFFFFF,&H%s000000,&H00000000,%d,0,0,0,100,100,0,0,1,%.1f,0.8,7,0,0,0,1\n\n",
		DefaultASSFontName, cfg.DanmakuFontSize, alphaHex, alphaHex, alphaHex, boldFlag, outline,
	))
	b.WriteString("[Events]\n")
	b.WriteString("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")

	for _, dm := range prepared {
		rawStart := dm.Entry.TimeSec + cfg.DanmakuOffsetSec
		endSec := rawStart + dm.DurationSec
		if endSec <= 0 {
			continue
		}
		startSec := rawStart
		if startSec < 0 {
			startSec = 0
		}
		colorTag := fmt.Sprintf(`\1c&H%s&`, dm.ASSColorBGR)
		switch dm.Entry.Mode {
		case dandan.ModeTop:
			b.WriteString(fmt.Sprintf(
				"Dialogue: 1,%s,%s,UvUDanmaku,,0,0,0,,{\\an8\\pos(%.1f,%.1f)%s}%s\n",
				formatASSTime(startSec), formatASSTime(endSec),
				float64(CanonicalPlayResX)/2.0, dm.Y, colorTag, dm.EscapedText,
			))
		case dandan.ModeBottom:
			b.WriteString(fmt.Sprintf(
				"Dialogue: 1,%s,%s,UvUDanmaku,,0,0,0,,{\\an8\\pos(%.1f,%.1f)%s}%s\n",
				formatASSTime(startSec), formatASSTime(endSec),
				float64(CanonicalPlayResX)/2.0, dm.Y, colorTag, dm.EscapedText,
			))
		default:
			startX := float64(CanonicalPlayResX)
			endX := -dm.EstWidth
			if rawStart < 0 && dm.DurationSec > 0 {
				progress0 := (-rawStart) / dm.DurationSec
				startX = float64(CanonicalPlayResX) - progress0*(float64(CanonicalPlayResX)+dm.EstWidth)
			}
			b.WriteString(fmt.Sprintf(
				"Dialogue: 0,%s,%s,UvUDanmaku,,0,0,0,,{\\an7\\move(%.1f,%.1f,%.1f,%.1f)%s}%s\n",
				formatASSTime(startSec), formatASSTime(endSec),
				startX, dm.Y, endX, dm.Y, colorTag, dm.EscapedText,
			))
		}
	}
	return b.String()
}
