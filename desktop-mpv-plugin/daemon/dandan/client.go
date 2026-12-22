package dandan

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/config"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/security"
)

const (
	maxJSONBytes = 4 * 1024 * 1024
)

type cachedBangumiAnime struct {
	anime     *BangumiAnime
	expiresAt time.Time
}

type Client struct {
	baseURL           string
	appID             string
	appSecret         string
	useProxy          bool
	proxyURL          string
	proxyAPIKey       string
	allowInsecureHTTP bool
	httpClient        *http.Client

	bgmMu    sync.Mutex
	bgmCache map[int64]cachedBangumiAnime
	bgmOrder []int64
}

type MatchRequest struct {
	FileName  string `json:"fileName"`
	FileHash  string `json:"fileHash"`
	FileSize  int64  `json:"fileSize"`
	MatchMode string `json:"matchMode"`
}

type MatchResponse struct {
	IsMatched bool          `json:"isMatched"`
	Matches   []MatchResult `json:"matches"`
}

type MatchResult struct {
	EpisodeID    int64  `json:"episodeId"`
	AnimeID      int64  `json:"animeId"`
	AnimeTitle   string `json:"animeTitle"`
	EpisodeTitle string `json:"episodeTitle"`
	Type         string `json:"type"`
	Shift        int    `json:"shift"`
}

type RawComment struct {
	Cid int64  `json:"cid"`
	P   string `json:"p"`
	M   string `json:"m"`
}

type CommentResponse struct {
	Count    int          `json:"count"`
	Comments []RawComment `json:"comments"`
}

type SearchAnimeResponse struct {
	Animes []AnimeSummary `json:"animes"`
}

type AnimeSummary struct {
	AnimeID    int64  `json:"animeId"`
	AnimeTitle string `json:"animeTitle"`
	Type       string `json:"type"`
	BangumiID  string `json:"bangumiId,omitempty"`
}

type BangumiResponse struct {
	Bangumi *BangumiAnime `json:"bangumi"`
}

type BangumiAnime struct {
	AnimeID    int64     `json:"animeId"`
	AnimeTitle string    `json:"animeTitle"`
	Type       string    `json:"type"`
	BangumiURL string    `json:"bangumiUrl,omitempty"`
	Episodes   []Episode `json:"episodes"`
}

type Episode struct {
	EpisodeID     int64  `json:"episodeId"`
	EpisodeNumber string `json:"episodeNumber"`
	EpisodeTitle  string `json:"episodeTitle"`
}

func NewClient(cfg config.Config) *Client {
	timeout := time.Duration(cfg.RequestTimeoutMillis) * time.Millisecond
	if timeout <= 0 {
		timeout = 12 * time.Second
	}
	baseURL := strings.TrimRight(cfg.DandanplayBaseURL, "/")
	proxyURL := strings.TrimRight(cfg.DandanplayProxyURL, "/")
	proxyKey := cfg.DandanplayProxyAPIKey
	useProxy := cfg.DandanplayUseProxy
	// If caller explicitly overrode DandanplayBaseURL to a custom endpoint without setting ProxyURL, respect it.
	if useProxy && proxyURL == "" && baseURL != "" && baseURL != config.DefaultDandanplayBaseURL {
		useProxy = false
	}
	if useProxy {
		if proxyURL == "" {
			proxyURL = security.DandanplayProxyURL()
		}
		if proxyKey == "" {
			proxyKey = security.GatewayAPIKey()
		}
	}
	return &Client{
		baseURL:           baseURL,
		appID:             cfg.DandanplayAppID,
		appSecret:         cfg.DandanplayAppSecret,
		useProxy:          useProxy,
		proxyURL:          proxyURL,
		proxyAPIKey:       proxyKey,
		allowInsecureHTTP: cfg.DanmakuAllowInsecureHTTP,
		httpClient:        config.BuildHTTPClient(timeout, cfg.NetworkProxyURL),
		bgmCache:          make(map[int64]cachedBangumiAnime),
	}
}

func (c *Client) effectiveBaseURL() (string, error) {
	target := c.baseURL
	if c.useProxy && c.proxyURL != "" {
		target = c.proxyURL
	}
	if err := ValidateEndpointURL(target, c.allowInsecureHTTP); err != nil {
		return "", err
	}
	return target, nil
}

// ValidateEndpointURL enforces HTTPS for non-loopback targets unless insecure fallback is opted in.
func ValidateEndpointURL(raw string, allowInsecure bool) error {
	u, err := url.Parse(raw)
	if err != nil {
		return err
	}
	switch strings.ToLower(u.Scheme) {
	case "https":
		return nil
	case "http":
		host := strings.ToLower(u.Hostname())
		if allowInsecure || host == "127.0.0.1" || host == "localhost" || host == "::1" {
			return nil
		}
		return fmt.Errorf("insecure http URL rejected: %s", u.Host)
	default:
		return fmt.Errorf("unsupported URL scheme: %s", u.Scheme)
	}
}

func (c *Client) doRequest(ctx context.Context, method, path, query string, body []byte) ([]byte, error) {
	base, err := c.effectiveBaseURL()
	if err != nil {
		return nil, err
	}
	fullURL := base + path
	if query != "" {
		fullURL += "?" + query
	}
	maxAttempts := 1
	if c.useProxy {
		maxAttempts = 2
	}
	for attempt := 1; attempt <= maxAttempts; attempt++ {
		var reader io.Reader
		if body != nil {
			reader = bytes.NewReader(body)
		}
		req, err := http.NewRequestWithContext(ctx, method, fullURL, reader)
		if err != nil {
			return nil, err
		}
		req.Header.Set("Accept", "application/json")
		if c.useProxy && strings.EqualFold(strings.TrimRight(c.proxyURL, "/"), security.DandanplayProxyURL()) {
			req.Header.Set("User-Agent", security.GatewayUserAgent())
		} else {
			req.Header.Set("User-Agent", config.DefaultUserAgent)
		}
		if body != nil {
			req.Header.Set("Content-Type", "application/json")
		}
		if c.useProxy && c.proxyURL != "" && c.proxyAPIKey != "" {
			req.Header.Set("Authorization", "Bearer "+c.proxyAPIKey)
		} else if c.appID != "" && c.appSecret != "" {
			ts := time.Now().Unix()
			req.Header.Set("X-AppId", c.appID)
			req.Header.Set("X-Timestamp", strconv.FormatInt(ts, 10))
			req.Header.Set("X-Signature", Signature(c.appID, ts, path, c.appSecret))
		}

		resp, err := c.httpClient.Do(req)
		if err != nil {
			return nil, err
		}
		if resp.StatusCode == http.StatusTooManyRequests && attempt < maxAttempts {
			retryAfter := strings.TrimSpace(resp.Header.Get("Retry-After"))
			errPayload, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
			resp.Body.Close()
			waitSec := 1
			if sec, convErr := strconv.Atoi(retryAfter); convErr == nil && sec >= 1 {
				waitSec = sec
			} else {
				var rl struct {
					Error struct {
						RetryAfterSeconds int `json:"retryAfterSeconds"`
					} `json:"error"`
				}
				if json.Unmarshal(errPayload, &rl) == nil && rl.Error.RetryAfterSeconds >= 1 {
					waitSec = rl.Error.RetryAfterSeconds
				}
			}
			if waitSec > 3 {
				waitSec = 3
			}
			select {
			case <-ctx.Done():
				return nil, ctx.Err()
			case <-time.After(time.Duration(waitSec) * time.Second):
			}
			continue
		}
		defer resp.Body.Close()
		if resp.StatusCode < 200 || resp.StatusCode >= 300 {
			errPayload, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
			return nil, fmt.Errorf("dandanplay HTTP %d: %s", resp.StatusCode, strings.TrimSpace(string(errPayload)))
		}
		data, err := io.ReadAll(io.LimitReader(resp.Body, maxJSONBytes+1))
		if err != nil {
			return nil, err
		}
		if len(data) > maxJSONBytes {
			return nil, fmt.Errorf("dandanplay response exceeded %d bytes", maxJSONBytes)
		}
		return data, nil
	}
	return nil, fmt.Errorf("dandanplay request exhausted")
}

func (c *Client) Match(ctx context.Context, fileName, fileHash string, fileSize int64) (*MatchResponse, error) {
	reqBody, err := json.Marshal(MatchRequest{
		FileName:  fileName,
		FileHash:  fileHash,
		FileSize:  fileSize,
		MatchMode: "hashAndFileName",
	})
	if err != nil {
		return nil, err
	}
	raw, err := c.doRequest(ctx, http.MethodPost, "/api/v2/match", "", reqBody)
	if err != nil {
		return nil, err
	}
	var out MatchResponse
	if err := json.Unmarshal(raw, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) Comments(ctx context.Context, episodeID int64, withRelated bool) ([]CommentEntry, error) {
	q := fmt.Sprintf("withRelated=%t&chConvert=1", withRelated)
	raw, err := c.doRequest(ctx, http.MethodGet, fmt.Sprintf("/api/v2/comment/%d", episodeID), q, nil)
	if err != nil {
		return nil, err
	}
	var resp CommentResponse
	if err := json.Unmarshal(raw, &resp); err != nil {
		return nil, err
	}
	out := make([]CommentEntry, 0, len(resp.Comments))
	for _, rc := range resp.Comments {
		parts := strings.Split(rc.P, ",")
		if len(parts) < 3 {
			continue
		}
		t, err1 := strconv.ParseFloat(strings.TrimSpace(parts[0]), 64)
		modeCode, err2 := strconv.Atoi(strings.TrimSpace(parts[1]))
		color, err3 := strconv.Atoi(strings.TrimSpace(parts[2]))
		if err1 != nil || err2 != nil || err3 != nil {
			continue
		}
		if strings.TrimSpace(rc.M) == "" {
			continue
		}
		out = append(out, CommentEntry{
			TimeSec:  t,
			Mode:     ModeFromCode(modeCode),
			Color:    color,
			Text:     rc.M,
			FontSize: 25,
			Source:   "DANDAN",
		})
	}
	return out, nil
}

func (c *Client) SearchAnime(ctx context.Context, keyword string) ([]AnimeSummary, error) {
	q := "keyword=" + url.QueryEscape(keyword)
	raw, err := c.doRequest(ctx, http.MethodGet, "/api/v2/search/anime", q, nil)
	if err != nil {
		return nil, err
	}
	var resp SearchAnimeResponse
	if err := json.Unmarshal(raw, &resp); err != nil {
		return nil, err
	}
	return resp.Animes, nil
}

func (c *Client) Bangumi(ctx context.Context, animeID int64) (*BangumiAnime, error) {
	now := time.Now()
	c.bgmMu.Lock()
	if c.bgmCache != nil {
		if entry, ok := c.bgmCache[animeID]; ok {
			if now.Before(entry.expiresAt) {
				c.bgmMu.Unlock()
				return entry.anime, nil
			}
			delete(c.bgmCache, animeID)
		}
	}
	c.bgmMu.Unlock()

	raw, err := c.doRequest(ctx, http.MethodGet, fmt.Sprintf("/api/v2/bangumi/%d", animeID), "", nil)
	if err != nil {
		return nil, err
	}
	var resp BangumiResponse
	if err := json.Unmarshal(raw, &resp); err != nil {
		return nil, err
	}
	if resp.Bangumi != nil {
		c.bgmMu.Lock()
		if c.bgmCache == nil {
			c.bgmCache = make(map[int64]cachedBangumiAnime)
		}
		if _, exists := c.bgmCache[animeID]; !exists {
			if len(c.bgmOrder) >= 64 {
				evict := c.bgmOrder[0]
				c.bgmOrder = c.bgmOrder[1:]
				delete(c.bgmCache, evict)
			}
			c.bgmOrder = append(c.bgmOrder, animeID)
		}
		c.bgmCache[animeID] = cachedBangumiAnime{
			anime:     resp.Bangumi,
			expiresAt: time.Now().Add(10 * time.Minute),
		}
		c.bgmMu.Unlock()
	}
	return resp.Bangumi, nil
}
