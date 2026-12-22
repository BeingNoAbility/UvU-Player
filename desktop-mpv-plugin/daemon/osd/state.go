package osd

import (
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/bangumi"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/dandan"
)

const (
	OverlayIDDanmaku = 10
	OverlayIDHud     = 20
	OverlayIDToast   = 21
)

type HUDMode string

const (
	HUDNone        HUDMode = "none"
	HUDComments    HUDMode = "comments"
	HUDManualMatch HUDMode = "manual_match"
)

type CommentsTab string

const (
	TabEpisodeComments CommentsTab = "episode"
	TabSubjectReviews  CommentsTab = "reviews"
)

type SearchTarget string

const (
	SearchTargetDanmaku SearchTarget = "danmaku"
	SearchTargetBangumi SearchTarget = "bangumi"
)

type SearchCandidate struct {
	ID       int64
	Title    string
	Subtitle string
	Episode  *dandan.Episode
}

type CommentsState struct {
	Tab              CommentsTab
	Loading          bool
	ErrorText        string
	SubjectID        *int64
	SubjectTitle     string
	EpisodeID        *int64
	EpisodeTitle     string
	EpisodeSort      *int
	AttributionSrc   bangumi.AttributionSource
	Conflict         bool
	Threads          []bangumi.EpisodeCommentThread
	Reviews          []bangumi.SubjectReviewSummary
	ReviewTotal      int
	SelectedIdx      int
	PageOffset       int
	ExpandedThreadID int64
	SelectedReview   *bangumi.ReviewDetail
	DetailScroll     int
	SpoilerRevealed  bool
}

type ManualSearchState struct {
	Target          SearchTarget
	Keyword         string
	Loading         bool
	ErrorText       string
	Candidates      []SearchCandidate // current page slice (max 8 visible per page)
	AllCandidates   []SearchCandidate // full Step-1 anime/subject list
	AllEpisodes     []SearchCandidate // full Step-2 episode list
	Page            int
	SavedAnimePage  int
	SavedAnimeIdx   int
	SelectedIdx     int
	PickingEpisodes bool
	PickedAnime     *SearchCandidate
	PromptActive    bool
}

type HUDRender struct {
	Data         string
	VisibleLines []string
}

func wrapRunes(s string, maxUnits int) []string {
	if maxUnits < 8 {
		maxUnits = 8
	}
	var out []string
	var cur []rune
	units := 0
	flush := func() {
		if len(cur) > 0 {
			out = append(out, string(cur))
			cur = nil
			units = 0
		}
	}
	for _, r := range s {
		if r == '\r' {
			continue
		}
		if r == '\n' {
			flush()
			continue
		}
		w := 1
		if r > 0x7f {
			w = 2
		}
		if units+w > maxUnits && len(cur) > 0 {
			flush()
		}
		cur = append(cur, r)
		units += w
	}
	flush()
	if len(out) == 0 {
		out = []string{""}
	}
	return out
}
