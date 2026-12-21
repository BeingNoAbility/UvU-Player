package dandan

import (
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
)

type Mode int

const (
	ModeScroll Mode = 1
	ModeBottom Mode = 4
	ModeTop    Mode = 5
)

func ModeFromCode(code int) Mode {
	switch code {
	case 4:
		return ModeBottom
	case 5:
		return ModeTop
	default:
		return ModeScroll
	}
}

type CommentEntry struct {
	TimeSec  float64
	Mode     Mode
	Color    int
	Text     string
	FontSize int
	Source   string
}

var biliDanmuRegex = regexp.MustCompile(`<d p="([^"]*)">([\s\S]*?)</d>`)

// ParseBiliXML mirrors BiliXmlSource.parse.
func ParseBiliXML(xml string) []CommentEntry {
	matches := biliDanmuRegex.FindAllStringSubmatch(xml, -1)
	out := make([]CommentEntry, 0, len(matches))
	for _, m := range matches {
		parts := strings.Split(m[1], ",")
		if len(parts) < 4 {
			continue
		}
		t, err1 := strconv.ParseFloat(parts[0], 64)
		modeCode, err2 := strconv.Atoi(parts[1])
		fontSize, err3 := strconv.Atoi(parts[2])
		color, err4 := strconv.Atoi(parts[3])
		if err1 != nil || err2 != nil || err3 != nil || err4 != nil {
			continue
		}
		text := unescapeXML(m[2])
		if strings.TrimSpace(text) == "" {
			continue
		}
		out = append(out, CommentEntry{
			TimeSec:  t,
			Mode:     ModeFromCode(modeCode),
			Color:    color,
			Text:     text,
			FontSize: fontSize,
			Source:   "BILI",
		})
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].TimeSec < out[j].TimeSec
	})
	return out
}

// FindSidecarXML looks for <video_stem>.xml or <video_stem>.danmaku.xml next to a local video file.
func FindSidecarXML(videoPath string) string {
	ext := filepath.Ext(videoPath)
	stem := strings.TrimSuffix(videoPath, ext)
	for _, cand := range []string{stem + ".xml", stem + ".danmaku.xml"} {
		if info, err := os.Stat(cand); err == nil && !info.IsDir() {
			return cand
		}
	}
	return ""
}

func unescapeXML(s string) string {
	r := strings.NewReplacer(
		"&lt;", "<",
		"&gt;", ">",
		"&quot;", `"`,
		"&apos;", "'",
		"&amp;", "&",
	)
	return r.Replace(s)
}
