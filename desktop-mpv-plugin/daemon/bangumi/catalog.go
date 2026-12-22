package bangumi

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/config"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/dandan"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/security"
)

const (
	bangumiJSONLimit          = 2 * 1024 * 1024
	officialBridgeDialTimeout = 2 * time.Second
	officialBridgeTotalTimout = 3 * time.Second
)

var ErrRateLimited = errors.New("bangumi HTTP 429")

type httpStatusError struct {
	statusCode int
	msg        string
}

func (e *httpStatusError) Error() string { return e.msg }

type Catalog interface {
	Search(ctx context.Context, keyword string, limit int) ([]Candidate, error)
	GetSubject(ctx context.Context, subjectID int64) (*Candidate, error)
}

// ExtendedCatalog exposes server-side type filtering and /v0/subjects/{id}/subjects sequel graph.
type ExtendedCatalog interface {
	Catalog
	SupportsRelatedSubjects() bool
	SearchWithTypes(ctx context.Context, keyword string, limit int, types []int) ([]Candidate, error)
	GetRelatedSubjects(ctx context.Context, subjectID int64) ([]RelatedSubject, error)
}

type HTTPCatalog struct {
	baseURL             string
	officialFallbackURL string
	gatewayMode         bool
	gatewayAPIKey       string
	allowInsecure       bool
	httpClient          *http.Client
	officialBridgeHTTP  *http.Client

	relMu    sync.Mutex
	relCache map[int64][]RelatedSubject
	relOrder []int64
}

func buildShortBridgeHTTPClient(proxyURL string) *http.Client {
	client := config.BuildHTTPClient(officialBridgeTotalTimout, proxyURL)
	if tr, ok := client.Transport.(*http.Transport); ok {
		tr.DialContext = (&net.Dialer{Timeout: officialBridgeDialTimeout, KeepAlive: 15 * time.Second}).DialContext
		tr.TLSHandshakeTimeout = officialBridgeDialTimeout
	}
	return client
}

func NewHTTPCatalog(cfg config.Config) *HTTPCatalog {
	timeout := time.Duration(cfg.RequestTimeoutMillis) * time.Millisecond
	if timeout <= 0 {
		timeout = 12 * time.Second
	}
	baseURL := strings.TrimRight(cfg.BangumiOfficialBaseURL, "/")
	isGateway := strings.EqualFold(strings.TrimSpace(cfg.BangumiSourcePreset), "GATEWAY") &&
		(baseURL == "" || baseURL == config.DefaultBangumiOfficialBase)
	apiKey := ""
	if isGateway {
		baseURL = security.BangumiGatewayAPIBaseURL()
		apiKey = security.GatewayAPIKey()
	}
	return &HTTPCatalog{
		baseURL:             baseURL,
		officialFallbackURL: config.DefaultBangumiOfficialBase,
		gatewayMode:         isGateway,
		gatewayAPIKey:       apiKey,
		allowInsecure:       cfg.DanmakuAllowInsecureHTTP,
		httpClient:          config.BuildHTTPClient(timeout, cfg.NetworkProxyURL),
		officialBridgeHTTP:  buildShortBridgeHTTPClient(cfg.NetworkProxyURL),
		relCache:            make(map[int64][]RelatedSubject),
	}
}

func (c *HTTPCatalog) SetOfficialFallbackURLForTest(url string) {
	c.officialFallbackURL = strings.TrimRight(url, "/")
}

func (c *HTTPCatalog) SetGatewayBaseURLForTest(url, apiKey string) {
	c.baseURL = strings.TrimRight(url, "/")
	c.gatewayMode = true
	c.gatewayAPIKey = apiKey
}

func (c *HTTPCatalog) SupportsRelatedSubjects() bool {
	if !c.gatewayMode {
		return true
	}
	return !sharedGatewayGate.IsOfficialBridgeOnCooldown()
}

type bangumiSubjectDTO struct {
	ID            int64   `json:"id"`
	Type          int     `json:"type"`
	Name          string  `json:"name"`
	NameCN        string  `json:"name_cn"`
	Date          *string `json:"date"`
	Eps           *int    `json:"eps"`
	TotalEpisodes *int    `json:"total_episodes"`
	Platform      *string `json:"platform"`
	Rating        *struct {
		Total *int `json:"total"`
	} `json:"rating"`
}

func (dto bangumiSubjectDTO) toCandidate() Candidate {
	title := strings.TrimSpace(dto.NameCN)
	if title == "" {
		title = strings.TrimSpace(dto.Name)
	}
	if title == "" {
		title = fmt.Sprintf("Subject #%d", dto.ID)
	}
	var orig *string
	if strings.TrimSpace(dto.Name) != "" {
		s := strings.TrimSpace(dto.Name)
		orig = &s
	}
	epCount := dto.TotalEpisodes
	if epCount == nil {
		epCount = dto.Eps
	}
	var ratingTotal *int
	if dto.Rating != nil && dto.Rating.Total != nil && *dto.Rating.Total >= 0 {
		v := *dto.Rating.Total
		ratingTotal = &v
	}
	var platform *string
	if dto.Platform != nil && strings.TrimSpace(*dto.Platform) != "" {
		p := strings.TrimSpace(*dto.Platform)
		platform = &p
	}
	t := dto.Type
	return Candidate{
		SubjectID:     dto.ID,
		Title:         title,
		OriginalTitle: orig,
		Date:          dto.Date,
		Type:          &t,
		EpisodeCount:  epCount,
		Platform:      platform,
		RatingTotal:   ratingTotal,
	}
}

func normalizeAllowedTypes(types []int) []int {
	var out []int
	seen := make(map[int]struct{})
	for _, t := range types {
		if (t == 2 || t == 6) {
			if _, ok := seen[t]; !ok {
				seen[t] = struct{}{}
				out = append(out, t)
			}
		}
	}
	if len(out) == 0 {
		return []int{2}
	}
	return out
}

func (c *HTTPCatalog) doJSON(ctx context.Context, client *http.Client, useGatewayAuth bool, method, fullURL string, body []byte, allowNotFound bool) ([]byte, error) {
	if err := dandan.ValidateEndpointURL(fullURL, c.allowInsecure); err != nil {
		return nil, err
	}
	if useGatewayAuth {
		if err := sharedGatewayGate.AwaitSlot(ctx); err != nil {
			return nil, err
		}
	}
	var reader io.Reader
	if body != nil {
		reader = bytes.NewReader(body)
	}
	req, err := http.NewRequestWithContext(ctx, method, fullURL, reader)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json")
	if useGatewayAuth {
		req.Header.Set("User-Agent", security.GatewayUserAgent())
	} else {
		req.Header.Set("User-Agent", config.DefaultUserAgent)
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if useGatewayAuth && c.gatewayAPIKey != "" {
		req.Header.Set("X-API-Key", c.gatewayAPIKey)
	}
	resp, err := client.Do(req)
	if err != nil {
		if useGatewayAuth && ctx.Err() == nil {
			sharedGatewayGate.RecordGatewayFailure()
		}
		return nil, err
	}
	defer resp.Body.Close()
	if allowNotFound && resp.StatusCode == http.StatusNotFound {
		if useGatewayAuth {
			sharedGatewayGate.RecordGatewaySuccess()
		}
		return nil, nil
	}
	if resp.StatusCode == http.StatusTooManyRequests {
		var sec int64
		if useGatewayAuth {
			sec = sharedGatewayGate.RecordRateLimit(resp.Header.Get("Retry-After"))
		} else if parsed, perr := strconv.ParseInt(strings.TrimSpace(resp.Header.Get("Retry-After")), 10, 64); perr == nil && parsed > 0 {
			sec = parsed
		}
		return nil, &RateLimitError{RemainingSec: sec}
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		if useGatewayAuth && resp.StatusCode >= 500 {
			sharedGatewayGate.RecordGatewayFailure()
		}
		return nil, &httpStatusError{statusCode: resp.StatusCode, msg: fmt.Sprintf("bangumi HTTP %d", resp.StatusCode)}
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, bangumiJSONLimit+1))
	if err != nil {
		if useGatewayAuth && ctx.Err() == nil {
			sharedGatewayGate.RecordGatewayFailure()
		}
		return nil, err
	}
	if len(raw) > bangumiJSONLimit {
		return nil, errBangumiResponseTooLarge
	}
	if useGatewayAuth {
		sharedGatewayGate.RecordGatewaySuccess()
	}
	return raw, nil
}

var errBangumiResponseTooLarge = errors.New("bangumi response too large")

func shouldFallbackFromGatewayErr(err error) bool {
	if err == nil || errors.Is(err, context.Canceled) || errors.Is(err, errBangumiResponseTooLarge) {
		return false
	}
	circuitOpen := sharedGatewayGate.IsGatewayCircuitOpen()
	var triggerable bool
	if errors.Is(err, ErrRateLimited) {
		triggerable = circuitOpen
	} else {
		var st *httpStatusError
		if errors.As(err, &st) {
			triggerable = st.statusCode >= 500
		} else {
			triggerable = true
		}
	}
	if !triggerable {
		return false
	}
	if !circuitOpen && sharedGatewayGate.IsOfficialBridgeOnCooldown() {
		return false
	}
	return true
}

func (c *HTTPCatalog) Search(ctx context.Context, keyword string, limit int) ([]Candidate, error) {
	return c.SearchWithTypes(ctx, keyword, limit, []int{2})
}

func (c *HTTPCatalog) searchDirect(ctx context.Context, client *http.Client, baseURL, trimmed string, limit int, allowed []int) ([]byte, error) {
	payload, _ := json.Marshal(map[string]any{
		"keyword": trimmed,
		"sort":    "match",
		"filter":  map[string]any{"type": allowed},
	})
	url := fmt.Sprintf("%s/v0/search/subjects?limit=%d&offset=0", baseURL, limit)
	return c.doJSON(ctx, client, false, http.MethodPost, url, payload, false)
}

func (c *HTTPCatalog) SearchWithTypes(ctx context.Context, keyword string, limit int, types []int) ([]Candidate, error) {
	trimmed := strings.TrimSpace(keyword)
	if trimmed == "" {
		return nil, nil
	}
	if limit <= 0 || limit > 20 {
		limit = 20
	}
	allowed := normalizeAllowedTypes(types)
	allowedSet := make(map[int]struct{}, len(allowed))
	for _, t := range allowed {
		allowedSet[t] = struct{}{}
	}

	var raw []byte
	var err error
	if c.gatewayMode {
		// Gateway POST /q injects type=2 only; bridge pure type=6 real drama via short-timeout OFFICIAL client.
		if _, ok := allowedSet[2]; !ok {
			if sharedGatewayGate.IsOfficialBridgeOnCooldown() {
				return nil, nil
			}
			raw, err = c.searchDirect(ctx, c.officialBridgeHTTP, c.officialFallbackURL, trimmed, limit, allowed)
			if err != nil {
				if !errors.Is(err, context.Canceled) {
					sharedGatewayGate.RecordOfficialBridgeFailure()
				}
				return nil, nil
			}
		} else if sharedGatewayGate.IsGatewayCircuitOpen() {
			raw, err = c.searchDirect(ctx, c.httpClient, c.officialFallbackURL, trimmed, limit, allowed)
		} else {
			payload, _ := json.Marshal(map[string]any{
				"k":      trimmed,
				"limit":  limit,
				"offset": 0,
				"sort":   "match",
			})
			raw, err = c.doJSON(ctx, c.httpClient, true, http.MethodPost, c.baseURL+"/q", payload, false)
			if err != nil && shouldFallbackFromGatewayErr(err) {
				raw, err = c.searchDirect(ctx, c.httpClient, c.officialFallbackURL, trimmed, limit, allowed)
			}
		}
	} else {
		raw, err = c.searchDirect(ctx, c.httpClient, c.baseURL, trimmed, limit, allowed)
	}
	if err != nil {
		return nil, err
	}
	var decoded struct {
		Data []bangumiSubjectDTO `json:"data"`
	}
	if err := json.Unmarshal(raw, &decoded); err != nil {
		return nil, err
	}
	var out []Candidate
	for _, item := range decoded.Data {
		if item.ID <= 0 {
			continue
		}
		if _, ok := allowedSet[item.Type]; ok {
			out = append(out, item.toCandidate())
		}
	}
	return out, nil
}

func (c *HTTPCatalog) GetSubject(ctx context.Context, subjectID int64) (*Candidate, error) {
	if subjectID <= 0 {
		return nil, nil
	}
	var raw []byte
	var err error
	if c.gatewayMode {
		if sharedGatewayGate.IsGatewayCircuitOpen() {
			raw, err = c.doJSON(ctx, c.httpClient, false, http.MethodGet, fmt.Sprintf("%s/v0/subjects/%d", c.officialFallbackURL, subjectID), nil, true)
		} else {
			raw, err = c.doJSON(ctx, c.httpClient, true, http.MethodGet, fmt.Sprintf("%s/s/%d", c.baseURL, subjectID), nil, true)
			if err != nil && shouldFallbackFromGatewayErr(err) {
				raw, err = c.doJSON(ctx, c.httpClient, false, http.MethodGet, fmt.Sprintf("%s/v0/subjects/%d", c.officialFallbackURL, subjectID), nil, true)
			}
		}
	} else {
		raw, err = c.doJSON(ctx, c.httpClient, false, http.MethodGet, fmt.Sprintf("%s/v0/subjects/%d", c.baseURL, subjectID), nil, true)
	}
	if err != nil || len(raw) == 0 {
		return nil, err
	}
	var dto bangumiSubjectDTO
	if err := json.Unmarshal(raw, &dto); err != nil {
		return nil, err
	}
	if dto.ID <= 0 || (dto.Type != 2 && dto.Type != 6) {
		return nil, nil
	}
	cand := dto.toCandidate()
	return &cand, nil
}

func (c *HTTPCatalog) GetRelatedSubjects(ctx context.Context, subjectID int64) ([]RelatedSubject, error) {
	if subjectID <= 0 {
		return nil, nil
	}
	c.relMu.Lock()
	if cached, ok := c.relCache[subjectID]; ok {
		c.relMu.Unlock()
		return cached, nil
	}
	c.relMu.Unlock()

	var raw []byte
	var err error
	if c.gatewayMode {
		if sharedGatewayGate.IsOfficialBridgeOnCooldown() {
			return nil, nil
		}
		url := fmt.Sprintf("%s/v0/subjects/%d/subjects", c.officialFallbackURL, subjectID)
		raw, err = c.doJSON(ctx, c.officialBridgeHTTP, false, http.MethodGet, url, nil, true)
		if err != nil {
			if !errors.Is(err, context.Canceled) {
				sharedGatewayGate.RecordOfficialBridgeFailure()
			}
			return nil, nil
		}
	} else {
		url := fmt.Sprintf("%s/v0/subjects/%d/subjects", c.baseURL, subjectID)
		raw, err = c.doJSON(ctx, c.httpClient, false, http.MethodGet, url, nil, true)
	}
	if err != nil || len(raw) == 0 {
		return nil, err
	}
	var items []RelatedSubject
	if err := json.Unmarshal(raw, &items); err != nil {
		return nil, err
	}
	var filtered []RelatedSubject
	for _, item := range items {
		if item.ID > 0 && (item.Type == 2 || item.Type == 6) {
			filtered = append(filtered, item)
		}
	}
	c.relMu.Lock()
	if _, exists := c.relCache[subjectID]; !exists {
		if len(c.relOrder) >= 64 {
			evict := c.relOrder[0]
			c.relOrder = c.relOrder[1:]
			delete(c.relCache, evict)
		}
		c.relOrder = append(c.relOrder, subjectID)
	}
	c.relCache[subjectID] = filtered
	c.relMu.Unlock()
	return filtered, nil
}
