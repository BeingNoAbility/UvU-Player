package danmaku

import (
	"fmt"
	"sort"
	"strings"
	"unicode"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/config"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/dandan"
)

const MergeWindowSec = 5.0

type PreprocessOptions struct {
	HideScroll      bool
	HideTop         bool
	HideBottom      bool
	HideColored     bool
	MergeDuplicates bool
	BlockedKeywords []string
}

func PreprocessOptionsFromConfig(cfg config.Config) PreprocessOptions {
	return PreprocessOptions{
		HideScroll:      !cfg.DanmakuShowScroll,
		HideTop:         !cfg.DanmakuShowTop,
		HideBottom:      !cfg.DanmakuShowBottom,
		HideColored:     !cfg.DanmakuShowColored,
		MergeDuplicates: cfg.DanmakuMergeDuplicates,
		BlockedKeywords: cfg.DanmakuBlockedKeywords,
	}
}

// NormalizeForDedup mirrors Kotlin DanmakuPreprocessor.normalizeForDedup:
// trims, lowercases, collapses whitespace runs to single space, and collapses
// >= 3 consecutive identical runes to 2 (preserving "100"!="10", "2022"!="202", "good"!="god").
func NormalizeForDedup(text string) string {
	trimmed := strings.TrimSpace(text)
	if trimmed == "" {
		return ""
	}
	lowered := strings.ToLower(trimmed)
	var out strings.Builder
	out.Grow(len(lowered))
	var prev rune = -1
	runLen := 0
	lastWasSpace := false
	for _, r := range lowered {
		if unicode.IsSpace(r) {
			if !lastWasSpace {
				out.WriteByte(' ')
				prev = ' '
				runLen = 1
				lastWasSpace = true
			}
			continue
		}
		lastWasSpace = false
		if r == prev {
			runLen++
			if runLen <= 2 {
				out.WriteRune(r)
			}
		} else {
			prev = r
			runLen = 1
			out.WriteRune(r)
		}
	}
	return out.String()
}

type mergeBucketKey struct {
	mode dandan.Mode
	norm string
}

type mergeBucket struct {
	firstTimeSec   float64
	outputIndex    int
	representative dandan.CommentEntry
	count          int
}

// PreprocessEntries mirrors Kotlin DanmakuPreprocessor.preprocess:
// chronological sort -> filter (type, colored, case-insensitive keywords) ->
// anchored 5-second (mode, normalizedText) duplicate merge emitting "原文 ×N".
func PreprocessEntries(entries []dandan.CommentEntry, opts PreprocessOptions) []dandan.CommentEntry {
	if len(entries) == 0 {
		return nil
	}

	isSorted := true
	for i := 1; i < len(entries); i++ {
		if entries[i-1].TimeSec > entries[i].TimeSec {
			isSorted = false
			break
		}
	}
	ordered := entries
	if !isSorted {
		ordered = make([]dandan.CommentEntry, len(entries))
		copy(ordered, entries)
		sort.SliceStable(ordered, func(i, j int) bool {
			return ordered[i].TimeSec < ordered[j].TimeSec
		})
	}

	var keywords []string
	if len(opts.BlockedKeywords) > 0 {
		seen := make(map[string]struct{}, len(opts.BlockedKeywords))
		for _, kw := range opts.BlockedKeywords {
			clean := strings.ToLower(strings.TrimSpace(kw))
			if clean == "" {
				continue
			}
			if _, ok := seen[clean]; ok {
				continue
			}
			seen[clean] = struct{}{}
			keywords = append(keywords, clean)
		}
	}

	filtered := make([]dandan.CommentEntry, 0, len(ordered))
	for _, e := range ordered {
		if strings.TrimSpace(e.Text) == "" {
			continue
		}
		switch e.Mode {
		case dandan.ModeScroll:
			if opts.HideScroll {
				continue
			}
		case dandan.ModeTop:
			if opts.HideTop {
				continue
			}
		case dandan.ModeBottom:
			if opts.HideBottom {
				continue
			}
		default:
			continue
		}
		if opts.HideColored && (e.Color&0xFFFFFF) != 0xFFFFFF {
			continue
		}
		if len(keywords) > 0 {
			lower := strings.ToLower(e.Text)
			blocked := false
			for _, kw := range keywords {
				if strings.Contains(lower, kw) {
					blocked = true
					break
				}
			}
			if blocked {
				continue
			}
		}
		filtered = append(filtered, e)
	}

	if !opts.MergeDuplicates || len(filtered) <= 1 {
		return filtered
	}

	out := make([]dandan.CommentEntry, 0, len(filtered))
	buckets := make(map[mergeBucketKey]*mergeBucket, len(filtered))

	for _, e := range filtered {
		norm := NormalizeForDedup(e.Text)
		if norm == "" {
			out = append(out, e)
			continue
		}
		key := mergeBucketKey{mode: e.Mode, norm: norm}
		if existing, ok := buckets[key]; ok && e.TimeSec-existing.firstTimeSec <= MergeWindowSec {
			existing.count++
		} else {
			if existing != nil && existing.count > 1 {
				rep := existing.representative
				rep.Text = fmt.Sprintf("%s ×%d", strings.TrimSpace(rep.Text), existing.count)
				out[existing.outputIndex] = rep
			}
			idx := len(out)
			out = append(out, e)
			buckets[key] = &mergeBucket{
				firstTimeSec:   e.TimeSec,
				outputIndex:    idx,
				representative: e,
				count:          1,
			}
		}
	}

	for _, b := range buckets {
		if b.count > 1 {
			rep := b.representative
			rep.Text = fmt.Sprintf("%s ×%d", strings.TrimSpace(rep.Text), b.count)
			out[b.outputIndex] = rep
		}
	}
	return out
}
