package osd

import (
	"fmt"
	"strings"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/danmaku"
)

const ManualCandidatesPerPage = 8

func RenderManualSearchHUD(st ManualSearchState) HUDRender {
	var b strings.Builder
	var visibleLines []string

	// Centered panel (1920x1080 canonical coordinates)
	b.WriteString(`{\an7\pos(220,120)\p1\bord2\shad0\1c&H161412&\1a&H18&\3c&H6A584A&\3a&H30&}m 0 0 l 1480 0 l 1480 840 l 0 840{\p0}` + "\n")
	b.WriteString(`{\an7\pos(220,120)\p1\bord0\shad0\1c&H2C241E&\1a&H10&}m 0 0 l 1480 0 l 1480 110 l 0 110{\p0}` + "\n")

	modeLabel := "[1] 弹幕番剧匹配 (Dandanplay)"
	altLabel := "[2] Bangumi 评论条目"
	dmCol, bgmCol := "FFD48A", "9C948C"
	if st.Target == SearchTargetBangumi {
		dmCol, bgmCol = "9C948C", "FFD48A"
	}

	b.WriteString(fmt.Sprintf(
		`{\an7\pos(256,138)\fnSans\fs28\b1\bord1\1c&HF6F2EC&}UvU 无输入法快速选番   {\fs22\1c&H%s&}%s   {\1c&H%s&}%s`+"\n",
		dmCol, modeLabel, bgmCol, altLabel,
	))

	totalItems := len(st.AllCandidates)
	if st.PickingEpisodes {
		totalItems = len(st.AllEpisodes)
	}
	if totalItems < len(st.Candidates) {
		totalItems = len(st.Candidates)
	}
	totalPages := 1
	if totalItems > 0 {
		totalPages = (totalItems + ManualCandidatesPerPage - 1) / ManualCandidatesPerPage
	}
	curPage := st.Page + 1
	if curPage < 1 {
		curPage = 1
	}
	if curPage > totalPages {
		curPage = totalPages
	}
	pageTag := ""
	if totalItems > 0 {
		pageTag = fmt.Sprintf("  ·  第 %d/%d 页（共 %d 项）", curPage, totalPages, totalItems)
	}

	subHead := fmt.Sprintf("当前关键词: 「%s」%s", st.Keyword, pageTag)
	if st.PickingEpisodes && st.PickedAnime != nil {
		subHead = fmt.Sprintf("选择分集: 《%s》%s (BS/Esc 返回番剧)", st.PickedAnime.Title, pageTag)
	}
	b.WriteString(fmt.Sprintf(`{\an7\pos(256,184)\fnSans\fs22\b0\bord1\1c&HCAC4BC&}%s`+"\n", danmaku.EscapeASSText(truncateDisplay(subHead, 68))))
	visibleLines = append(visibleLines, subHead)

	y := 252.0
	if st.Loading {
		msg := "正在检索候选列表..."
		b.WriteString(fmt.Sprintf(`{\an7\pos(260,%.0f)\fnSans\fs25\bord1\1c&HE6E2DC&}%s`+"\n", y, msg))
		visibleLines = append(visibleLines, msg)
	} else if st.ErrorText != "" {
		msg := "检索提示: " + st.ErrorText
		b.WriteString(fmt.Sprintf(`{\an7\pos(260,%.0f)\fnSans\fs23\bord1\1c&H8E9AFF&}%s`+"\n", y, danmaku.EscapeASSText(msg)))
		visibleLines = append(visibleLines, msg)
	} else if len(st.Candidates) == 0 {
		msg := "未找到候选条目；可按 K 弹出轻量关键词输入框，或 Tab 切换检索源"
		b.WriteString(fmt.Sprintf(`{\an7\pos(260,%.0f)\fnSans\fs23\bord1\1c&HB8B0A8&}%s`+"\n", y, msg))
		visibleLines = append(visibleLines, msg)
	} else {
		for idx, cand := range st.Candidates {
			if idx >= ManualCandidatesPerPage {
				break
			}
			selected := idx == st.SelectedIdx
			if selected {
				b.WriteString(fmt.Sprintf(`{\an7\pos(244,%.0f)\p1\bord0\shad0\1c&H3E3228&\1a&H28&}m 0 0 l 1432 0 l 1432 62 l 0 62{\p0}`+"\n", y-6))
			}
			rowColor := "EFECE6"
			marker := " "
			if selected {
				rowColor = "FFD998"
				marker = "▶"
			}
			line := fmt.Sprintf("%s [%d] %s", marker, idx+1, cand.Title)
			if cand.Subtitle != "" {
				line += "   ·   " + cand.Subtitle
			}
			b.WriteString(fmt.Sprintf(`{\an7\pos(260,%.0f)\fnSans\fs24\b1\bord1\1c&H%s&}%s`+"\n", y, rowColor, danmaku.EscapeASSText(truncateDisplay(line, 66))))
			visibleLines = append(visibleLines, line)
			y += 72
		}
	}

	b.WriteString(`{\an7\pos(220,886)\p1\bord0\shad0\1c&H241E1A&\1a&H12&}m 0 0 l 1480 0 l 1480 74 l 0 74{\p0}` + "\n")
	footer := "1-8 / ↑↓+Enter 选择  |  ←→/PgUpDn 翻页  |  K: 输入关键词  |  Tab: 切换源  |  BS/Esc: 返回/关闭"
	b.WriteString(fmt.Sprintf(`{\an7\pos(256,910)\fnSans\fs20\b0\bord1\1c&HC0C4CA&}%s`, danmaku.EscapeASSText(footer)))

	return HUDRender{Data: b.String(), VisibleLines: visibleLines}
}

func RenderToast(text string) string {
	if strings.TrimSpace(text) == "" {
		return ""
	}
	return fmt.Sprintf(
		`{\an7\pos(42,36)\p1\bord1\shad0\1c&H181412&\1a&H28&\3c&H605044&}m 0 0 l 760 0 l 760 54 l 0 54{\p0}`+"\n"+
			`{\an7\pos(60,48)\fnSans\fs22\b1\bord1\1c&HFFF2DF&\3c&H000000&}%s`,
		danmaku.EscapeASSText(truncateDisplay(text, 48)),
	)
}
