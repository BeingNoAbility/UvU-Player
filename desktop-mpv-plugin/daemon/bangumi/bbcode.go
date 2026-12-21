package bangumi

import (
	"strconv"
	"strings"
)

const (
	maxInputLength     = 20000
	maxURLLength       = 2048
	maxTagLength       = 96
	maxEmojiLength     = 32
	maxDepth           = 8
	maxNodes           = 1024
	minTextSize        = 8
	maxTextSize        = 48
	maxPhotoPathLength = 512
)

var safeColorNames = map[string]bool{
	"black": true, "white": true, "red": true, "green": true,
	"blue": true, "gray": true, "yellow": true,
}

var classicTextStickers = []string{
	"=A=", "=w=", "-w=", "S_S", "=v=", "@_@", "=W=", "TAT",
	"T_T", "='=", "=3=", "= ='", "=///=", "=.,=", ":P", "LOL",
}

type NodeKind int

const (
	NodeText NodeKind = iota
	NodeStyled
	NodeLink
	NodeImage
	NodeEmoji
)

type TextStyle string

const (
	StyleBold      TextStyle = "BOLD"
	StyleItalic    TextStyle = "ITALIC"
	StyleUnderline TextStyle = "UNDERLINE"
	StyleStrike    TextStyle = "STRIKE"
	StyleQuote     TextStyle = "QUOTE"
	StyleSpoiler   TextStyle = "SPOILER"
	StyleColor     TextStyle = "COLOR"
	StyleSize      TextStyle = "SIZE"
)

type RichTextNode struct {
	Kind     NodeKind
	Text     string
	Style    TextStyle
	Value    string
	URL      string
	HasURL   bool
	Emoji    string
	Children []RichTextNode
}

type RichText struct {
	Nodes      []RichTextNode
	HasSpoiler bool
}

type frame struct {
	tag        string
	opening    string
	value      string
	nodes      []RichTextNode
	totalNodes *int
}

func (f *frame) appendNode(n RichTextNode) {
	if *f.totalNodes >= maxNodes {
		return
	}
	if n.Kind == NodeText {
		f.appendText(n.Text)
		return
	}
	f.nodes = append(f.nodes, n)
	*f.totalNodes++
}

func (f *frame) appendText(txt string) {
	if txt == "" || *f.totalNodes >= maxNodes {
		return
	}
	if n := len(f.nodes); n > 0 && f.nodes[n-1].Kind == NodeText {
		f.nodes[n-1].Text += txt
		return
	}
	f.nodes = append(f.nodes, RichTextNode{Kind: NodeText, Text: txt})
	*f.totalNodes++
}

func (f *frame) toNode() RichTextNode {
	switch f.tag {
	case "b":
		return RichTextNode{Kind: NodeStyled, Style: StyleBold, Children: f.nodes}
	case "i":
		return RichTextNode{Kind: NodeStyled, Style: StyleItalic, Children: f.nodes}
	case "u":
		return RichTextNode{Kind: NodeStyled, Style: StyleUnderline, Children: f.nodes}
	case "s":
		return RichTextNode{Kind: NodeStyled, Style: StyleStrike, Children: f.nodes}
	case "quote":
		return RichTextNode{Kind: NodeStyled, Style: StyleQuote, Children: f.nodes}
	case "mask", "spoiler":
		return RichTextNode{Kind: NodeStyled, Style: StyleSpoiler, Children: f.nodes}
	case "color":
		return RichTextNode{Kind: NodeStyled, Style: StyleColor, Value: f.value, Children: f.nodes}
	case "size":
		return RichTextNode{Kind: NodeStyled, Style: StyleSize, Value: f.value, Children: f.nodes}
	case "url":
		dest := SafeRemoteURL(f.value)
		if dest == "" {
			dest = PlainText(f.nodes)
			dest = SafeRemoteURL(dest)
		}
		if dest != "" {
			return RichTextNode{Kind: NodeLink, URL: dest, HasURL: true, Children: f.nodes}
		}
		return RichTextNode{Kind: NodeText, Text: f.opening + PlainText(f.nodes) + "[/url]"}
	default:
		return RichTextNode{Kind: NodeText, Text: f.opening + PlainText(f.nodes)}
	}
}

func ParseBBCode(source string, imageBaseURL string) RichText {
	if imageBaseURL == "" {
		imageBaseURL = "https://lain.bgm.tv"
	}
	runes := []rune(source)
	truncated := source
	overLimit := len(runes) > maxInputLength
	if overLimit {
		truncated = string(runes[:maxInputLength])
	}

	totalNodes := 0
	root := &frame{tag: "", opening: "", totalNodes: &totalNodes}
	stack := []*frame{root}
	idx := 0
	for idx < len(truncated) && totalNodes < maxNodes {
		if code, nextIdx, ok := parseEmojiAt(truncated, idx); ok {
			stack[len(stack)-1].appendNode(RichTextNode{Kind: NodeEmoji, Emoji: code})
			idx = nextIdx
			continue
		}
		if truncated[idx] != '[' {
			nextTag := strings.IndexByte(truncated[idx:], '[')
			nextEmoji := strings.IndexByte(truncated[idx:], '(')
			end := len(truncated)
			if nextTag >= 0 {
				end = idx + nextTag
			}
			if nextEmoji >= 0 && idx+nextEmoji < end {
				end = idx + nextEmoji
			}
			if end < idx+1 {
				end = idx + 1
			}
			stack[len(stack)-1].appendText(truncated[idx:end])
			idx = end
			continue
		}
		relClose := strings.IndexByte(truncated[idx+1:], ']')
		if relClose < 0 || relClose+1 > maxTagLength {
			stack[len(stack)-1].appendText("[")
			idx++
			continue
		}
		closeIdx := idx + 1 + relClose
		literal := truncated[idx : closeIdx+1]
		tok, ok := parseTag(literal)
		if !ok {
			stack[len(stack)-1].appendText(literal)
			idx = closeIdx + 1
			continue
		}
		if tok.closing {
			cur := stack[len(stack)-1]
			if len(stack) == 1 || cur.tag != tok.name {
				cur.appendText(literal)
			} else {
				stack = stack[:len(stack)-1]
				stack[len(stack)-1].appendNode(cur.toNode())
			}
			idx = closeIdx + 1
			continue
		}
		if tok.name == "img" {
			closingRel := indexFold(truncated[closeIdx+1:], "[/img]")
			if closingRel < 0 {
				stack[len(stack)-1].appendText(literal)
				idx = closeIdx + 1
			} else {
				closing := closeIdx + 1 + closingRel
				rawURL := strings.TrimSpace(truncated[closeIdx+1 : closing])
				safe := SafeRemoteURL(rawURL)
				stack[len(stack)-1].appendNode(RichTextNode{Kind: NodeImage, URL: safe, HasURL: safe != ""})
				idx = closing + len("[/img]")
			}
			continue
		}
		if tok.name == "photo" {
			closingRel := indexFold(truncated[closeIdx+1:], "[/photo]")
			if closingRel < 0 {
				stack[len(stack)-1].appendText(literal)
				idx = closeIdx + 1
			} else {
				closing := closeIdx + 1 + closingRel
				rawPath := strings.TrimSpace(truncated[closeIdx+1 : closing])
				safePath := SafePhotoPath(rawPath)
				imgURL := ""
				if safePath != "" {
					imgURL = strings.TrimRight(imageBaseURL, "/") + "/pic/photo/l/" + safePath
				}
				stack[len(stack)-1].appendNode(RichTextNode{Kind: NodeImage, URL: imgURL, HasURL: imgURL != ""})
				idx = closing + len("[/photo]")
			}
			continue
		}
		if len(stack) >= maxDepth || !isSupportedOpening(tok) {
			stack[len(stack)-1].appendText(literal)
			idx = closeIdx + 1
			continue
		}
		stack = append(stack, &frame{tag: tok.name, opening: literal, value: tok.value, totalNodes: &totalNodes})
		idx = closeIdx + 1
	}
	if idx < len(truncated) {
		rem := []rune(truncated[idx:])
		if len(rem) > 64 {
			rem = rem[:64]
		}
		root.appendText(string(rem) + "...")
	}
	for len(stack) > 1 {
		unfinished := stack[len(stack)-1]
		stack = stack[:len(stack)-1]
		stack[len(stack)-1].appendText(unfinished.opening)
		for _, n := range unfinished.nodes {
			stack[len(stack)-1].appendNode(n)
		}
	}
	if overLimit {
		root.appendText("...")
	}
	return RichText{
		Nodes:      root.nodes,
		HasSpoiler: containsSpoiler(root.nodes),
	}
}

func SafePhotoPath(value string) string {
	trimmed := strings.TrimSpace(value)
	if len(trimmed) < 1 || len(trimmed) > maxPhotoPathLength {
		return ""
	}
	if strings.HasPrefix(trimmed, "/") || strings.HasPrefix(trimmed, `\`) {
		return ""
	}
	if strings.HasPrefix(trimmed, "//") || strings.Contains(trimmed, "://") {
		return ""
	}
	if strings.ContainsAny(trimmed, "?#") {
		return ""
	}
	for _, seg := range strings.Split(trimmed, "/") {
		if seg == "" || seg == "." || seg == ".." {
			return ""
		}
	}
	for _, r := range trimmed {
		if !((r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '.' || r == '/' || r == '_' || r == '-') {
			return ""
		}
	}
	return trimmed
}

func SafeRemoteURL(value string) string {
	trimmed := strings.TrimSpace(value)
	if len(trimmed) < 1 || len(trimmed) > maxURLLength {
		return ""
	}
	colon := strings.IndexByte(trimmed, ':')
	if colon <= 0 {
		return ""
	}
	scheme := strings.ToLower(trimmed[:colon])
	if scheme != "http" && scheme != "https" {
		return ""
	}
	if !strings.HasPrefix(trimmed[colon+1:], "//") {
		return ""
	}
	return trimmed
}

type tagToken struct {
	name    string
	value   string
	closing bool
}

func parseTag(literal string) (tagToken, bool) {
	body := strings.TrimSpace(literal[1 : len(literal)-1])
	if body == "" {
		return tagToken{}, false
	}
	closing := strings.HasPrefix(body, "/")
	content := body
	if closing {
		content = strings.TrimSpace(body[1:])
	}
	eq := strings.IndexByte(content, '=')
	namePart := content
	valPart := ""
	if eq >= 0 {
		namePart = content[:eq]
		valPart = strings.TrimSpace(content[eq+1:])
	}
	name := strings.ToLower(strings.TrimSpace(namePart))
	if name == "" {
		return tagToken{}, false
	}
	for _, r := range name {
		if !((r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z')) {
			return tagToken{}, false
		}
	}
	if closing && valPart != "" {
		return tagToken{}, false
	}
	return tagToken{name: name, value: valPart, closing: closing}, true
}

func isSupportedOpening(tok tagToken) bool {
	switch tok.name {
	case "b", "i", "u", "s", "quote", "mask", "spoiler":
		return tok.value == ""
	case "url":
		return tok.value == "" || SafeRemoteURL(tok.value) != ""
	case "color":
		return isSafeColor(tok.value)
	case "size":
		n, err := strconv.Atoi(tok.value)
		return err == nil && n >= minTextSize && n <= maxTextSize
	default:
		return false
	}
}

func isSafeColor(v string) bool {
	if v == "" {
		return false
	}
	lower := strings.ToLower(v)
	if safeColorNames[lower] {
		return true
	}
	if len(lower) < 4 || len(lower) > 9 || lower[0] != '#' {
		return false
	}
	for i := 1; i < len(lower); i++ {
		c := lower[i]
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
			return false
		}
	}
	return true
}

func parseEmojiAt(source string, idx int) (string, int, bool) {
	if source[idx] != '(' {
		return "", 0, false
	}
	for _, code := range classicTextStickers {
		lit := "(" + code + ")"
		if strings.HasPrefix(source[idx:], lit) {
			return code, idx + len(lit), true
		}
	}
	relClose := strings.IndexByte(source[idx+1:], ')')
	if relClose < 0 || relClose+1 > maxEmojiLength {
		return "", 0, false
	}
	code := source[idx+1 : idx+1+relClose]
	if !(strings.HasPrefix(code, "bgm") || strings.HasPrefix(code, "musume_") || strings.HasPrefix(code, "blake_")) {
		return "", 0, false
	}
	for _, r := range code {
		if !((r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '_') {
			return "", 0, false
		}
	}
	return code, idx + 2 + relClose, true
}

func indexFold(haystack, needle string) int {
	n := len(needle)
	for i := 0; i+n <= len(haystack); i++ {
		if strings.EqualFold(haystack[i:i+n], needle) {
			return i
		}
	}
	return -1
}

func containsSpoiler(nodes []RichTextNode) bool {
	for _, n := range nodes {
		if n.Kind == NodeStyled && n.Style == StyleSpoiler {
			return true
		}
		if containsSpoiler(n.Children) {
			return true
		}
	}
	return false
}

func PlainText(nodes []RichTextNode) string {
	var b strings.Builder
	var walk func(list []RichTextNode)
	walk = func(list []RichTextNode) {
		for _, n := range list {
			switch n.Kind {
			case NodeText:
				b.WriteString(n.Text)
			case NodeStyled, NodeLink:
				walk(n.Children)
			case NodeImage:
				b.WriteString(n.URL)
			case NodeEmoji:
				b.WriteByte('(')
				b.WriteString(n.Emoji)
				b.WriteByte(')')
			}
		}
	}
	walk(nodes)
	return b.String()
}

// RenderDisplayText renders BBCode nodes for OSD display, masking [mask]/[spoiler] unless revealed.
func (r RichText) RenderDisplayText(revealSpoiler bool) string {
	var b strings.Builder
	var walk func(list []RichTextNode, masked bool)
	walk = func(list []RichTextNode, masked bool) {
		for _, n := range list {
			switch n.Kind {
			case NodeText:
				if masked {
					b.WriteString("[剧透已隐藏 · 按P展开]")
				} else {
					b.WriteString(n.Text)
				}
			case NodeStyled:
				if n.Style == StyleSpoiler && !revealSpoiler {
					b.WriteString("[剧透已隐藏 · 按P展开]")
				} else if n.Style == StyleQuote {
					b.WriteString("「")
					walk(n.Children, masked)
					b.WriteString("」")
				} else {
					walk(n.Children, masked)
				}
			case NodeLink:
				walk(n.Children, masked)
			case NodeImage:
				if n.HasURL {
					b.WriteString("[图片]")
				} else {
					b.WriteString("[图片]")
				}
			case NodeEmoji:
				b.WriteByte('(')
				b.WriteString(n.Emoji)
				b.WriteByte(')')
			}
		}
	}
	walk(r.Nodes, false)
	return b.String()
}
