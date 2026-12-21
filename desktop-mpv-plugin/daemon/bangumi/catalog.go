package bangumi

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/config"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/dandan"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/security"
)

const bangumiJSONLimit = 2 * 1024 * 1024

var ErrRateLimited = errors.New("bangumi HTTP 429")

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
	baseURL       string
	gatewayMode   bool
	gatewayAPIKey string
	allowInsecure bool
	httpClient    *http.Client

	relMu    sync.Mutex
	relCache map[int64][]RelatedSubject
	relOrder []int64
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
		baseURL:       baseURL,
		gatewayMode:   isGateway,
		gatewayAPIKey: apiKey,
		allowInsecure: cfg.DanmakuAllowInsecureHTTP,
		httpClient:    config.BuildHTTPClient(timeout, cfg.NetworkProxyURL),
		relCache:      make(map[int64][]RelatedSubject),
	}
}

func (c *HTTPCatalog) SupportsRelatedSubjects() bool {
	return !c.gatewayMode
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

func (c *HTTPCatalog) doJSON(ctx context.Context, method, fullURL string, body []byte, allowNotFound bool) ([]byte, error) {
	if err := dandan.ValidateEndpointURL(fullURL, c.allowInsecure); err != nil {
		return nil, err
	}
	if c.gatewayMode {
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
	if c.gatewayMode {
		req.Header.Set("User-Agent", security.GatewayUserAgent())
	} else {
		req.Header.Set("User-Agent", config.DefaultUserAgent)
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if c.gatewayMode && c.gatewayAPIKey != "" {
		req.Header.Set("X-API-Key", c.gatewayAPIKey)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if allowNotFound && resp.StatusCode == http.StatusNotFound {
		return nil, nil
	}
	if resp.StatusCode == http.StatusTooManyRequests {
		if c.gatewayMode {
			sharedGatewayGate.RecordRateLimit(resp.Header.Get("Retry-After"))
		}
		return nil, ErrRateLimited
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("bangumi HTTP %d", resp.StatusCode)
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, bangumiJSONLimit+1))
	if err != nil {
		return nil, err
	}
	if len(raw) > bangumiJSONLimit {
		return nil, fmt.Errorf("bangumi response too large")
	}
	return raw, nil
}

func (c *HTTPCatalog) Search(ctx context.Context, keyword string, limit int) ([]Candidate, error) {
	return c.SearchWithTypes(ctx, keyword, limit, []int{2})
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
		// Gateway POST /q injects type=2 only.
		if _, ok := allowedSet[2]; !ok {
			return nil, nil
		}
		payload, _ := json.Marshal(map[string]any{
			"k":      trimmed,
			"limit":  limit,
			"offset": 0,
			"sort":   "match",
		})
		raw, err = c.doJSON(ctx, http.MethodPost, c.baseURL+"/q", payload, false)
	} else {
		payload, _ := json.Marshal(map[string]any{
			"keyword": trimmed,
			"sort":    "match",
			"filter":  map[string]any{"type": allowed},
		})
		url := fmt.Sprintf("%s/v0/search/subjects?limit=%d&offset=0", c.baseURL, limit)
		raw, err = c.doJSON(ctx, http.MethodPost, url, payload, false)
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
	url := fmt.Sprintf("%s/v0/subjects/%d", c.baseURL, subjectID)
	if c.gatewayMode {
		url = fmt.Sprintf("%s/s/%d", c.baseURL, subjectID)
	}
	raw, err := c.doJSON(ctx, http.MethodGet, url, nil, true)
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
	if subjectID <= 0 || c.gatewayMode {
		return nil, nil
	}
	c.relMu.Lock()
	if cached, ok := c.relCache[subjectID]; ok {
		c.relMu.Unlock()
		return cached, nil
	}
	c.relMu.Unlock()

	url := fmt.Sprintf("%s/v0/subjects/%d/subjects", c.baseURL, subjectID)
	raw, err := c.doJSON(ctx, http.MethodGet, url, nil, true)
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
