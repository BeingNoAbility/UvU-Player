package osd

import (
	"fmt"
	"strings"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/bangumi"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/danmaku"
)

const (
	commentsContentStartY = 178.0
	commentsContentMaxY   = 968.0
)

func buildReviewDetailLines(st CommentsState) []string {
	rev := st.SelectedReview
	if rev == nil {
		return nil
	}
	allBody := wrapRunes(rev.Content.RenderDisplayText(st.SpoilerRevealed), 52)
	for _, reply := range rev.Comments {
		allBody = append(allBody, wrapRunes(fmt.Sprintf("↳ %s: %s", reply.Author, reply.Content.RenderDisplayText(st.SpoilerRevealed)), 52)...)
	}
	return allBody
}

// MaxReviewDetailScroll returns the maximum valid DetailScroll line offset for the currently opened review.
func MaxReviewDetailScroll(st CommentsState) int {
	allBody := buildReviewDetailLines(st)
	if len(allBody) == 0 {
		return 0
	}
	availH := commentsContentMaxY - (commentsContentStartY + 34.0)
	visibleLines := int(availH / 28.0)
	if visibleLines < 1 {
		visibleLines = 1
	}
	if len(allBody) <= visibleLines {
		return 0
	}
	return len(allBody) - visibleLines
}

func measureThreadHeight(th bangumi.EpisodeCommentThread, expanded, spoilerRevealed bool) float64 {
	h := 26.0 // author meta line
	bodyLines := wrapRunes(th.Content.RenderDisplayText(spoilerRevealed), 52)
	maxBody := 3
	if expanded {
		maxBody = 6
	}
	if len(bodyLines) > maxBody {
		h += float64(maxBody) * 25.0
	} else {
		h += float64(len(bodyLines)) * 25.0
	}
	if expanded && len(th.Replies) > 0 {
		for ri, rep := range th.Replies {
			if ri >= 4 {
				break
			}
			rtxt := fmt.Sprintf("↳ %s: %s", rep.Author, rep.Content.RenderDisplayText(spoilerRevealed))
			h += float64(len(wrapRunes(rtxt, 48))) * 22.0
		}
	}
	return h + 10.0
}

func measureReviewHeight(rev bangumi.SubjectReviewSummary) float64 {
	h := 28.0
	if len(wrapRunes(rev.Summary, 52)) > 0 {
		h += 24.0
	}
	return h + 14.0
}

// computeViewportStart dynamically anchors the scroll viewport so selectedIdx ALWAYS fits inside availH,
// regardless of wrapped lines or expanded reply threads above it.
func computeViewportStart(heights []float64, selectedIdx int, availH float64) int {
	n := len(heights)
	if n == 0 {
		return 0
	}
	if selectedIdx < 0 {
		selectedIdx = 0
	}
	if selectedIdx >= n {
		selectedIdx = n - 1
	}
	used := heights[selectedIdx]
	start := selectedIdx
	for start > 0 {
		if used+heights[start-1] > availH {
			break
		}
		start--
		used += heights[start]
	}
	return start
}

func RenderCommentsHUD(st CommentsState) HUDRender {
	var b strings.Builder
	var visibleLines []string

	// Right-side drawer container (1920x1080 canonical coordinates)
	b.WriteString(`{\an7\pos(1140,32)\p1\bord1.5\shad0\1c&H161210&\1a&H1E&\3c&H5C4D42&\3a&H30&}m 0 0 l 748 0 l 748 1016 l 0 1016{\p0}` + "\n")

	// Header accent bar
	b.WriteString(`{\an7\pos(1140,32)\p1\bord0\shad0\1c&H322822&\1a&H10&}m 0 0 l 748 0 l 748 92 l 0 92{\p0}` + "\n")

	title := st.SubjectTitle
	if strings.TrimSpace(title) == "" {
		title = "Bangumi 剧集评论"
	}
	epInfo := ""
	if st.EpisodeSort != nil {
		epInfo = fmt.Sprintf("第%d话", *st.EpisodeSort)
	}
	if strings.TrimSpace(st.EpisodeTitle) != "" {
		if epInfo != "" {
			epInfo += " · "
		}
		epInfo += st.EpisodeTitle
	}
	headerLine := title
	if epInfo != "" {
		headerLine += " (" + epInfo + ")"
	}
	b.WriteString(fmt.Sprintf(
		`{\an7\pos(1162,46)\fnSans\fs26\b1\bord1\1c&HF6F1EC&\3c&H000000&}%s`+"\n",
		danmaku.EscapeASSText(truncateDisplay(headerLine, 42)),
	))
	visibleLines = append(visibleLines, headerLine)

	badge := "未匹配条目 (按 M 手动搜番)"
	badgeColor := "90A8FF"
	if st.SubjectID != nil && *st.SubjectID > 0 {
		if st.Conflict {
			badge = fmt.Sprintf("bgm#%d · 多候选冲突，请按 M 确认", *st.SubjectID)
			badgeColor = "70B8FF"
		} else {
			badge = fmt.Sprintf("bgm#%d · %s", *st.SubjectID, st.AttributionSrc)
			badgeColor = "98E0B0"
		}
	}
	b.WriteString(fmt.Sprintf(
		`{\an7\pos(1162,82)\fnSans\fs18\b0\bord1\1c&H%s&\3c&H000000&}%s`+"\n",
		badgeColor,
		danmaku.EscapeASSText(badge),
	))

	// Tab header + dynamic idx/total position indicator
	epTabColor, revTabColor := "8C8580", "8C8580"
	posCounter := ""
	if st.Tab == TabEpisodeComments {
		epTabColor = "FFD088"
		if len(st.Threads) > 0 {
			posCounter = fmt.Sprintf("  %d/%d", clampIdx(st.SelectedIdx, len(st.Threads))+1, len(st.Threads))
		}
	} else {
		revTabColor = "FFD088"
		if st.SelectedReview != nil {
			allLen := len(buildReviewDetailLines(st))
			if allLen > 0 {
				curLine := st.DetailScroll + 1
				if curLine > allLen {
					curLine = allLen
				}
				posCounter = fmt.Sprintf("  行 %d/%d", curLine, allLen)
			}
		} else if len(st.Reviews) > 0 {
			posCounter = fmt.Sprintf("  %d/%d", clampIdx(st.SelectedIdx, len(st.Reviews))+1, len(st.Reviews))
		}
	}
	b.WriteString(fmt.Sprintf(
		`{\an7\pos(1162,134)\fnSans\fs21\b1\bord1\1c&H%s&\3c&H000000&}[1] 单集评论 (%d)    {\1c&H%s&}[2] 条目长评 (%d){\fs18\1c&HB8B0A8&}%s`+"\n",
		epTabColor, len(st.Threads), revTabColor, len(st.Reviews), posCounter,
	))

	y := commentsContentStartY
	maxY := commentsContentMaxY

	if st.Loading {
		msg := "正在加载 Bangumi 评论..."
		b.WriteString(fmt.Sprintf(`{\an7\pos(1168,%.0f)\fnSans\fs22\bord1\1c&HE0E0E0&}%s`+"\n", y, msg))
		visibleLines = append(visibleLines, msg)
	} else if st.ErrorText != "" {
		msg := "加载提示: " + st.ErrorText
		for _, ln := range wrapRunes(msg, 46) {
			if y > maxY {
				break
			}
			b.WriteString(fmt.Sprintf(`{\an7\pos(1168,%.0f)\fnSans\fs21\bord1\1c&H8E9AFF&}%s`+"\n", y, danmaku.EscapeASSText(ln)))
			visibleLines = append(visibleLines, ln)
			y += 30
		}
	} else if st.Tab == TabSubjectReviews && st.SelectedReview != nil {
		// Render selected long review detail + comments
		rev := st.SelectedReview
		detailHead := fmt.Sprintf("《%s》 · %s (← 返回列表)", rev.Title, rev.Author)
		b.WriteString(fmt.Sprintf(`{\an7\pos(1168,%.0f)\fnSans\fs22\b1\bord1\1c&HFFD8A8&}%s`+"\n", y, danmaku.EscapeASSText(truncateDisplay(detailHead, 46))))
		visibleLines = append(visibleLines, detailHead)
		y += 34

		allBody := buildReviewDetailLines(st)
		maxScroll := MaxReviewDetailScroll(st)
		startLine := st.DetailScroll
		if startLine < 0 {
			startLine = 0
		}
		if startLine > maxScroll {
			startLine = maxScroll
		}
		for i := startLine; i < len(allBody); i++ {
			if y+26 > maxY {
				break
			}
			b.WriteString(fmt.Sprintf(`{\an7\pos(1168,%.0f)\fnSans\fs20\b0\bord1\1c&HF0ECE6&}%s`+"\n", y, danmaku.EscapeASSText(allBody[i])))
			visibleLines = append(visibleLines, allBody[i])
			y += 28
		}
	} else if st.Tab == TabSubjectReviews {
		if len(st.Reviews) == 0 {
			msg := "暂无条目长评"
			b.WriteString(fmt.Sprintf(`{\an7\pos(1168,%.0f)\fnSans\fs21\bord1\1c&HB8B0A8&}%s`+"\n", y, msg))
			visibleLines = append(visibleLines, msg)
		} else {
			heights := make([]float64, len(st.Reviews))
			for i, rev := range st.Reviews {
				heights[i] = measureReviewHeight(rev)
			}
			pageStart := computeViewportStart(heights, st.SelectedIdx, maxY-y)
			for idx := pageStart; idx < len(st.Reviews); idx++ {
				if idx > pageStart && y+heights[idx] > maxY {
					break
				}
				rev := st.Reviews[idx]
				selected := idx == st.SelectedIdx
				prefix := "  "
				titleColor := "ECE8E2"
				if selected {
					prefix = "▶ "
					titleColor = "FFD896"
					b.WriteString(fmt.Sprintf(`{\an7\pos(1152,%.0f)\p1\bord0\shad0\1c&H382E26&\1a&H38&}m 0 0 l 724 0 l 724 58 l 0 58{\p0}`+"\n", y-4))
				}
				head := fmt.Sprintf("%s%s · %s (回帖 %d)", prefix, rev.Title, rev.Author, rev.Replies)
				b.WriteString(fmt.Sprintf(`{\an7\pos(1164,%.0f)\fnSans\fs21\b1\bord1\1c&H%s&}%s`+"\n", y, titleColor, danmaku.EscapeASSText(truncateDisplay(head, 48))))
				visibleLines = append(visibleLines, head)
				y += 28
				for _, sumLn := range wrapRunes(rev.Summary, 52) {
					if y+24 > maxY {
						break
					}
					b.WriteString(fmt.Sprintf(`{\an7\pos(1182,%.0f)\fnSans\fs18\b0\bord1\1c&HCAC4BC&}%s`+"\n", y, danmaku.EscapeASSText(sumLn)))
					y += 24
					break
				}
				y += 14
			}
		}
	} else {
		// Episode Comments Thread list (dynamically height-anchored so SelectedIdx is never clipped)
		if len(st.Threads) == 0 {
			msg := "暂无单集吐槽评论 (可按 ←→ 切换条目长评或 M 手动匹配)"
			for _, ln := range wrapRunes(msg, 46) {
				b.WriteString(fmt.Sprintf(`{\an7\pos(1168,%.0f)\fnSans\fs21\bord1\1c&HB8B0A8&}%s`+"\n", y, danmaku.EscapeASSText(ln)))
				visibleLines = append(visibleLines, ln)
				y += 28
			}
		} else {
			heights := make([]float64, len(st.Threads))
			for i, th := range st.Threads {
				heights[i] = measureThreadHeight(th, th.ID == st.ExpandedThreadID, st.SpoilerRevealed)
			}
			pageStart := computeViewportStart(heights, st.SelectedIdx, maxY-y)
			for idx := pageStart; idx < len(st.Threads); idx++ {
				if idx > pageStart && y+48 > maxY {
					break
				}
				th := st.Threads[idx]
				selected := idx == st.SelectedIdx
				expanded := th.ID == st.ExpandedThreadID

				if selected {
					b.WriteString(fmt.Sprintf(`{\an7\pos(1152,%.0f)\p1\bord0\shad0\1c&H342C25&\1a&H34&}m 0 0 l 724 0 l 724 28 l 0 28{\p0}`+"\n", y-2))
				}
				marker := " "
				if selected {
					marker = "▶"
				}
				meta := fmt.Sprintf("%s %s", marker, th.Author)
				if th.ReactionCount > 0 {
					meta += fmt.Sprintf("  +%d", th.ReactionCount)
				}
				if len(th.Replies) > 0 {
					if expanded {
						meta += fmt.Sprintf("  [▾ 收起 %d 回复]", len(th.Replies))
					} else {
						meta += fmt.Sprintf("  [▸ %d 回复]", len(th.Replies))
					}
				}
				b.WriteString(fmt.Sprintf(`{\an7\pos(1162,%.0f)\fnSans\fs20\b1\bord1\1c&HFFD89A&}%s`+"\n", y, danmaku.EscapeASSText(truncateDisplay(meta, 50))))
				visibleLines = append(visibleLines, meta)
				y += 26

				bodyLines := wrapRunes(th.Content.RenderDisplayText(st.SpoilerRevealed), 52)
				maxBody := 3
				if expanded {
					maxBody = 6
				}
				for bi, bln := range bodyLines {
					if bi >= maxBody || y+24 > maxY {
						break
					}
					b.WriteString(fmt.Sprintf(`{\an7\pos(1180,%.0f)\fnSans\fs20\b0\bord1\1c&HF4F0EA&}%s`+"\n", y, danmaku.EscapeASSText(bln)))
					visibleLines = append(visibleLines, bln)
					y += 25
				}

				if expanded && len(th.Replies) > 0 {
					for ri, rep := range th.Replies {
						if ri >= 4 || y+24 > maxY {
							break
						}
						rtxt := fmt.Sprintf("↳ %s: %s", rep.Author, rep.Content.RenderDisplayText(st.SpoilerRevealed))
						for _, rln := range wrapRunes(rtxt, 48) {
							if y+22 > maxY {
								break
							}
							b.WriteString(fmt.Sprintf(`{\an7\pos(1196,%.0f)\fnSans\fs18\b0\bord1\1c&HD0CBC2&}%s`+"\n", y, danmaku.EscapeASSText(rln)))
							visibleLines = append(visibleLines, rln)
							y += 22
						}
					}
				}
				y += 10
			}
		}
	}

	// Footer hint bar
	b.WriteString(`{\an7\pos(1140,982)\p1\bord0\shad0\1c&H241E1A&\1a&H14&}m 0 0 l 748 0 l 748 66 l 0 66{\p0}` + "\n")
	spoilerState := "P:展开剧透"
	if st.SpoilerRevealed {
		spoilerState = "P:隐藏剧透"
	}
	footer := fmt.Sprintf("↑↓移动  ←→切Tab/返回  Enter展开  %s  M:换番  C/Esc:关", spoilerState)
	b.WriteString(fmt.Sprintf(`{\an7\pos(1158,998)\fnSans\fs18\b0\bord1\1c&HBEC0C4&}%s`, danmaku.EscapeASSText(footer)))

	return HUDRender{Data: b.String(), VisibleLines: visibleLines}
}

func clampIdx(idx, n int) int {
	if idx < 0 {
		return 0
	}
	if idx >= n {
		return n - 1
	}
	return idx
}

func truncateDisplay(s string, maxRunes int) string {
	r := []rune(s)
	if len(r) <= maxRunes {
		return s
	}
	return string(r[:maxRunes-1]) + "…"
}
