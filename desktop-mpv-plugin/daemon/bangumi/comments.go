package bangumi

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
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
	maxEpisodePages          = 32
	commentCacheTTL          = 5 * time.Minute
	episodeCacheMaxEntries   = 24
	commentsCacheMaxEntries  = 48
	detachedLeaderTimeout    = 20 * time.Second
)

type cacheItem[V any] struct {
	val       V
	expiresAt time.Time
	accessSeq int64
}

type inFlightCall[V any] struct {
	done       chan struct{}
	val        V
	err        error
	generation int64
}

// CommentMemoryCache provides TTL + LRU + singleflight caching with a detached leader goroutine
// (so rapid episode switching / caller ctx cancellation never aborts a shared in-flight request)
// and generation-guarded Clear().
type CommentMemoryCache[K comparable, V any] struct {
	mu            sync.Mutex
	ttl           time.Duration
	maxEntries    int
	leaderTimeout time.Duration
	nowFunc       func() time.Time
	entries       map[K]cacheItem[V]
	inFlight      map[K]*inFlightCall[V]
	accessSeq     int64
	generation    int64
}

func NewCommentMemoryCache[K comparable, V any](ttl time.Duration, maxEntries int) *CommentMemoryCache[K, V] {
	if ttl <= 0 {
		ttl = commentCacheTTL
	}
	if maxEntries <= 0 {
		maxEntries = 32
	}
	return &CommentMemoryCache[K, V]{
		ttl:           ttl,
		maxEntries:    maxEntries,
		leaderTimeout: detachedLeaderTimeout,
		nowFunc:       time.Now,
		entries:       make(map[K]cacheItem[V]),
		inFlight:      make(map[K]*inFlightCall[V]),
	}
}

func (c *CommentMemoryCache[K, V]) SetNowFunc(fn func() time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if fn == nil {
		c.nowFunc = time.Now
	} else {
		c.nowFunc = fn
	}
}

func (c *CommentMemoryCache[K, V]) Clear() {
	c.mu.Lock()
	c.generation++
	c.entries = make(map[K]cacheItem[V])
	c.inFlight = make(map[K]*inFlightCall[V])
	c.mu.Unlock()
}

func (c *CommentMemoryCache[K, V]) GetOrLoad(ctx context.Context, key K, loader func(context.Context) (V, error)) (V, error) {
	var zero V
	if err := ctx.Err(); err != nil {
		return zero, err
	}

	c.mu.Lock()
	now := c.nowFunc()
	for k, item := range c.entries {
		if !now.Before(item.expiresAt) {
			delete(c.entries, k)
		}
	}
	if item, ok := c.entries[key]; ok {
		c.accessSeq++
		item.accessSeq = c.accessSeq
		c.entries[key] = item
		val := item.val
		c.mu.Unlock()
		return val, nil
	}
	call, exists := c.inFlight[key]
	if !exists {
		gen := c.generation
		call = &inFlightCall[V]{done: make(chan struct{}), generation: gen}
		c.inFlight[key] = call
		timeout := c.leaderTimeout
		go func() {
			leaderCtx, cancel := context.WithTimeout(context.Background(), timeout)
			defer cancel()
			val, err := loader(leaderCtx)
			c.mu.Lock()
			call.val = val
			call.err = err
			if c.inFlight[key] == call {
				delete(c.inFlight, key)
			}
			if err == nil && call.generation == c.generation {
				for len(c.entries) >= c.maxEntries {
					var oldestK K
					var oldestSeq int64
					first := true
					for k, it := range c.entries {
						if first || it.accessSeq < oldestSeq {
							oldestK = k
							oldestSeq = it.accessSeq
							first = false
						}
					}
					if first {
						break
					}
					delete(c.entries, oldestK)
				}
				c.accessSeq++
				c.entries[key] = cacheItem[V]{
					val:       val,
					expiresAt: c.nowFunc().Add(c.ttl),
					accessSeq: c.accessSeq,
				}
			}
			close(call.done)
			c.mu.Unlock()
		}()
	}
	c.mu.Unlock()

	select {
	case <-ctx.Done():
		return zero, ctx.Err()
	case <-call.done:
		return call.val, call.err
	}
}

type EpisodeRef struct {
	ID           int64
	SubjectID    int64
	Type         int
	Ep           *float64
	Sort         float64
	Name         string
	NameCN       string
	CommentCount int
}

type EpisodeReply struct {
	ID        int64
	Author    string
	CreatedAt int64
	Content   RichText
}

type EpisodeCommentThread struct {
	ID            int64
	Author        string
	CreatedAt     int64
	Content       RichText
	Replies       []EpisodeReply
	ReactionCount int
}

type SubjectReviewSummary struct {
	ID        int64
	BlogID    int64
	Author    string
	Title     string
	Summary   string
	Replies   int
	UpdatedAt int64
}

type ReviewDetail struct {
	BlogID   int64
	Title    string
	Author   string
	Content  RichText
	Comments []EpisodeReply
}

type CommentProvider interface {
	ResolveEpisodes(ctx context.Context, subjectID int64) ([]EpisodeRef, error)
	GetEpisodeComments(ctx context.Context, episodeID int64) ([]EpisodeCommentThread, error)
	GetSubjectReviews(ctx context.Context, subjectID int64, limit int, offset int) ([]SubjectReviewSummary, int, error)
	GetReviewDetail(ctx context.Context, blogID int64) (*ReviewDetail, error)
}

type HTTPCommentClient struct {
	officialBase         string
	nextBase             string
	imageBase            string
	fallbackOfficialBase string
	fallbackNextBase     string
	fallbackImageBase    string
	gatewayMode          bool
	gatewayAPIKey        string
	allowInsecure        bool
	httpClient           *http.Client
	episodeCache         *CommentMemoryCache[int64, []EpisodeRef]
	commentsCache        *CommentMemoryCache[int64, []EpisodeCommentThread]
}

func NewHTTPCommentClient(cfg config.Config) *HTTPCommentClient {
	timeout := time.Duration(cfg.RequestTimeoutMillis) * time.Millisecond
	if timeout <= 0 {
		timeout = 12 * time.Second
	}
	officialBase := strings.TrimRight(cfg.BangumiOfficialBaseURL, "/")
	nextBase := strings.TrimRight(cfg.BangumiNextBaseURL, "/")
	imageBase := strings.TrimRight(cfg.BangumiImageBaseURL, "/")
	isGateway := strings.EqualFold(strings.TrimSpace(cfg.BangumiSourcePreset), "GATEWAY") &&
		(officialBase == "" || officialBase == config.DefaultBangumiOfficialBase)
	apiKey := ""
	if isGateway {
		officialBase = security.BangumiGatewayAPIBaseURL()
		nextBase = officialBase
		imageBase = security.BangumiGatewayImageBaseURL()
		apiKey = security.GatewayAPIKey()
	}
	return &HTTPCommentClient{
		officialBase:         officialBase,
		nextBase:             nextBase,
		imageBase:            imageBase,
		fallbackOfficialBase: config.DefaultBangumiOfficialBase,
		fallbackNextBase:     config.DefaultBangumiNextBase,
		fallbackImageBase:    config.DefaultBangumiImageBase,
		gatewayMode:          isGateway,
		gatewayAPIKey:        apiKey,
		allowInsecure:        cfg.DanmakuAllowInsecureHTTP,
		httpClient:           config.BuildHTTPClient(timeout, cfg.NetworkProxyURL),
		episodeCache:         NewCommentMemoryCache[int64, []EpisodeRef](commentCacheTTL, episodeCacheMaxEntries),
		commentsCache:        NewCommentMemoryCache[int64, []EpisodeCommentThread](commentCacheTTL, commentsCacheMaxEntries),
	}
}

func (c *HTTPCommentClient) SetFallbackURLsForTest(officialBase, nextBase string) {
	c.fallbackOfficialBase = strings.TrimRight(officialBase, "/")
	c.fallbackNextBase = strings.TrimRight(nextBase, "/")
}

func (c *HTTPCommentClient) SetGatewayBaseURLForTest(url, apiKey string) {
	c.officialBase = strings.TrimRight(url, "/")
	c.nextBase = c.officialBase
	c.gatewayMode = true
	c.gatewayAPIKey = apiKey
}

type userDTO struct {
	ID       int64  `json:"id"`
	Username string `json:"username"`
	Nickname string `json:"nickname"`
}

func resolveAuthorName(u *userDTO, fallback *userDTO, creatorID int64) string {
	for _, cand := range []*userDTO{u, fallback} {
		if cand != nil {
			if s := strings.TrimSpace(cand.Nickname); s != "" {
				return s
			}
			if s := strings.TrimSpace(cand.Username); s != "" {
				return s
			}
		}
	}
	if creatorID > 0 {
		return fmt.Sprintf("用户#%d", creatorID)
	}
	return "匿名用户"
}

func (c *HTTPCommentClient) getJSON(ctx context.Context, useGatewayAuth bool, fullURL string, limit int64) ([]byte, error) {
	if err := dandan.ValidateEndpointURL(fullURL, c.allowInsecure); err != nil {
		return nil, err
	}
	if useGatewayAuth {
		if err := sharedGatewayGate.AwaitSlot(ctx); err != nil {
			return nil, err
		}
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, fullURL, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json")
	if useGatewayAuth {
		req.Header.Set("User-Agent", security.GatewayUserAgent())
	} else {
		req.Header.Set("User-Agent", config.DefaultUserAgent)
	}
	if useGatewayAuth && c.gatewayAPIKey != "" {
		req.Header.Set("X-API-Key", c.gatewayAPIKey)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		if useGatewayAuth && ctx.Err() == nil {
			sharedGatewayGate.RecordGatewayFailure()
		}
		return nil, err
	}
	defer resp.Body.Close()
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
		return nil, &httpStatusError{statusCode: resp.StatusCode, msg: fmt.Sprintf("bangumi HTTP %d for %s", resp.StatusCode, fullURL)}
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if err != nil {
		if useGatewayAuth && ctx.Err() == nil {
			sharedGatewayGate.RecordGatewayFailure()
		}
		return nil, err
	}
	if int64(len(raw)) > limit {
		return nil, fmt.Errorf("%w (%d bytes)", errBangumiResponseTooLarge, limit)
	}
	if useGatewayAuth {
		sharedGatewayGate.RecordGatewaySuccess()
	}
	return raw, nil
}

func (c *HTTPCommentClient) getWithFallback(ctx context.Context, gatewayURL, officialURL string, limit int64) ([]byte, bool, error) {
	if !c.gatewayMode {
		raw, err := c.getJSON(ctx, false, officialURL, limit)
		return raw, false, err
	}
	if sharedGatewayGate.IsGatewayCircuitOpen() {
		raw, err := c.getJSON(ctx, false, officialURL, limit)
		return raw, true, err
	}
	raw, err := c.getJSON(ctx, true, gatewayURL, limit)
	if err != nil && shouldFallbackFromGatewayErr(err) {
		raw, err = c.getJSON(ctx, false, officialURL, limit)
		return raw, true, err
	}
	return raw, false, err
}

func (c *HTTPCommentClient) ResolveEpisodes(ctx context.Context, subjectID int64) ([]EpisodeRef, error) {
	if subjectID <= 0 {
		return nil, nil
	}
	return c.episodeCache.GetOrLoad(ctx, subjectID, func(loadCtx context.Context) ([]EpisodeRef, error) {
		var out []EpisodeRef
		offset := 0
		for page := 0; page < maxEpisodePages; page++ {
			offURL := fmt.Sprintf("%s/v0/episodes?subject_id=%d&limit=200&offset=%d", c.fallbackOfficialBase, subjectID, offset)
			if !c.gatewayMode {
				offURL = fmt.Sprintf("%s/v0/episodes?subject_id=%d&limit=200&offset=%d", c.officialBase, subjectID, offset)
			}
			gwURL := fmt.Sprintf("%s/e/%d?type=-1&limit=100&offset=%d", c.officialBase, subjectID, offset)
			raw, _, err := c.getWithFallback(loadCtx, gwURL, offURL, 2*1024*1024)
			if err != nil {
				return nil, err
			}
			var dto struct {
				Data []struct {
					ID        int64    `json:"id"`
					SubjectID int64    `json:"subject_id"`
					Type      int      `json:"type"`
					Ep        *float64 `json:"ep"`
					Sort      float64  `json:"sort"`
					Name      string   `json:"name"`
					NameCN    string   `json:"name_cn"`
					Comment   int      `json:"comment"`
				} `json:"data"`
				Total int `json:"total"`
			}
			if err := json.Unmarshal(raw, &dto); err != nil {
				return nil, err
			}
			for _, ep := range dto.Data {
				if ep.SubjectID != 0 && ep.SubjectID != subjectID {
					return nil, fmt.Errorf("episode subject mismatch: %d != %d", ep.SubjectID, subjectID)
				}
				if ep.ID > 0 {
					out = append(out, EpisodeRef{
						ID:           ep.ID,
						SubjectID:    subjectID,
						Type:         ep.Type,
						Ep:           ep.Ep,
						Sort:         ep.Sort,
						Name:         ep.Name,
						NameCN:       ep.NameCN,
						CommentCount: ep.Comment,
					})
				}
			}
			if len(dto.Data) == 0 || offset+len(dto.Data) >= dto.Total {
				break
			}
			offset += len(dto.Data)
		}
		return out, nil
	})
}

func (c *HTTPCommentClient) GetEpisodeComments(ctx context.Context, episodeID int64) ([]EpisodeCommentThread, error) {
	if episodeID <= 0 {
		return nil, nil
	}
	return c.commentsCache.GetOrLoad(ctx, episodeID, func(loadCtx context.Context) ([]EpisodeCommentThread, error) {
		offURL := fmt.Sprintf("%s/episodes/%d/comments", c.fallbackNextBase, episodeID)
		if !c.gatewayMode {
			offURL = fmt.Sprintf("%s/episodes/%d/comments", c.nextBase, episodeID)
		}
		gwURL := fmt.Sprintf("%s/ec/%d", c.officialBase, episodeID)
		raw, usedFallback, err := c.getWithFallback(loadCtx, gwURL, offURL, 4*1024*1024)
		if err != nil {
			return nil, err
		}
		imgBase := c.imageBase
		if usedFallback {
			imgBase = c.fallbackImageBase
		}
		var dtos []struct {
			ID        int64    `json:"id"`
			MainID    int64    `json:"mainID"`
			CreatorID int64    `json:"creatorID"`
			CreatedAt int64    `json:"createdAt"`
			Content   string   `json:"content"`
			User      *userDTO `json:"user"`
			Creator   *userDTO `json:"creator"`
			Replies   []struct {
				ID        int64    `json:"id"`
				MainID    int64    `json:"mainID"`
				CreatorID int64    `json:"creatorID"`
				CreatedAt int64    `json:"createdAt"`
				Content   string   `json:"content"`
				User      *userDTO `json:"user"`
				Creator   *userDTO `json:"creator"`
			} `json:"replies"`
			Reactions []struct {
				Users []json.RawMessage `json:"users"`
			} `json:"reactions"`
		}
		if err := json.Unmarshal(raw, &dtos); err != nil {
			return nil, err
		}
		out := make([]EpisodeCommentThread, 0, len(dtos))
		seen := make(map[int64]bool, len(dtos))
		for _, item := range dtos {
			if item.ID <= 0 || seen[item.ID] {
				continue
			}
			if item.MainID != 0 && item.MainID != episodeID {
				return nil, fmt.Errorf("comment mainID mismatch: %d != %d", item.MainID, episodeID)
			}
			seen[item.ID] = true
			var replies []EpisodeReply
			for _, r := range item.Replies {
				if r.ID <= 0 {
					continue
				}
				replies = append(replies, EpisodeReply{
					ID:        r.ID,
					Author:    resolveAuthorName(r.User, r.Creator, r.CreatorID),
					CreatedAt: r.CreatedAt,
					Content:   ParseBBCode(r.Content, imgBase),
				})
			}
			reactCount := 0
			for _, rx := range item.Reactions {
				reactCount += len(rx.Users)
			}
			out = append(out, EpisodeCommentThread{
				ID:            item.ID,
				Author:        resolveAuthorName(item.User, item.Creator, item.CreatorID),
				CreatedAt:     item.CreatedAt,
				Content:       ParseBBCode(item.Content, imgBase),
				Replies:       replies,
				ReactionCount: reactCount,
			})
		}
		return out, nil
	})
}

func (c *HTTPCommentClient) GetSubjectReviews(ctx context.Context, subjectID int64, limit int, offset int) ([]SubjectReviewSummary, int, error) {
	if subjectID <= 0 {
		return nil, 0, nil
	}
	if limit <= 0 || limit > 20 {
		limit = 20
	}
	if offset < 0 {
		offset = 0
	}
	offURL := fmt.Sprintf("%s/subjects/%d/reviews?limit=%d&offset=%d", c.fallbackNextBase, subjectID, limit, offset)
	if !c.gatewayMode {
		offURL = fmt.Sprintf("%s/subjects/%d/reviews?limit=%d&offset=%d", c.nextBase, subjectID, limit, offset)
	}
	gwURL := fmt.Sprintf("%s/rv/%d?limit=%d&offset=%d", c.officialBase, subjectID, limit, offset)
	raw, _, err := c.getWithFallback(ctx, gwURL, offURL, 2*1024*1024)
	if err != nil {
		return nil, 0, err
	}
	var dto struct {
		Data []struct {
			ID    int64    `json:"id"`
			User  *userDTO `json:"user"`
			Entry *struct {
				ID        int64  `json:"id"`
				UID       int64  `json:"uid"`
				Title     string `json:"title"`
				Summary   string `json:"summary"`
				Replies   int    `json:"replies"`
				UpdatedAt int64  `json:"updatedAt"`
			} `json:"entry"`
		} `json:"data"`
		Total int `json:"total"`
	}
	if err := json.Unmarshal(raw, &dto); err != nil {
		return nil, 0, err
	}
	var out []SubjectReviewSummary
	for _, r := range dto.Data {
		if r.Entry == nil || r.Entry.ID <= 0 {
			continue
		}
		out = append(out, SubjectReviewSummary{
			ID:        r.ID,
			BlogID:    r.Entry.ID,
			Author:    resolveAuthorName(r.User, nil, r.Entry.UID),
			Title:     r.Entry.Title,
			Summary:   r.Entry.Summary,
			Replies:   r.Entry.Replies,
			UpdatedAt: r.Entry.UpdatedAt,
		})
	}
	return out, dto.Total, nil
}

func (c *HTTPCommentClient) GetReviewDetail(ctx context.Context, blogID int64) (*ReviewDetail, error) {
	if blogID <= 0 {
		return nil, nil
	}
	offURL := fmt.Sprintf("%s/blogs/%d", c.fallbackNextBase, blogID)
	if !c.gatewayMode {
		offURL = fmt.Sprintf("%s/blogs/%d", c.nextBase, blogID)
	}
	gwURL := fmt.Sprintf("%s/rd/%d", c.officialBase, blogID)
	raw, usedFallback, err := c.getWithFallback(ctx, gwURL, offURL, 2*1024*1024)
	if err != nil {
		return nil, err
	}
	imgBase := c.imageBase
	if usedFallback {
		imgBase = c.fallbackImageBase
	}
	var dto struct {
		ID      int64    `json:"id"`
		UID     int64    `json:"uid"`
		User    *userDTO `json:"user"`
		Title   string   `json:"title"`
		Content string   `json:"content"`
	}
	if err := json.Unmarshal(raw, &dto); err != nil {
		return nil, err
	}
	var replies []EpisodeReply
	offCommentsURL := fmt.Sprintf("%s/blogs/%d/comments", c.fallbackNextBase, blogID)
	if !c.gatewayMode {
		offCommentsURL = fmt.Sprintf("%s/blogs/%d/comments", c.nextBase, blogID)
	}
	gwCommentsURL := fmt.Sprintf("%s/rdc/%d", c.officialBase, blogID)
	commentsRaw, _, cerr := c.getWithFallback(ctx, gwCommentsURL, offCommentsURL, 2*1024*1024)
	if cerr == nil {
		var cdtos []struct {
			ID        int64    `json:"id"`
			CreatorID int64    `json:"creatorID"`
			CreatedAt int64    `json:"createdAt"`
			Content   string   `json:"content"`
			User      *userDTO `json:"user"`
			Creator   *userDTO `json:"creator"`
		}
		if json.Unmarshal(commentsRaw, &cdtos) == nil {
			for _, cd := range cdtos {
				if cd.ID > 0 {
					replies = append(replies, EpisodeReply{
						ID:        cd.ID,
						Author:    resolveAuthorName(cd.User, cd.Creator, cd.CreatorID),
						CreatedAt: cd.CreatedAt,
						Content:   ParseBBCode(cd.Content, imgBase),
					})
				}
			}
		}
	}
	return &ReviewDetail{
		BlogID:   dto.ID,
		Title:    dto.Title,
		Author:   resolveAuthorName(dto.User, nil, dto.UID),
		Content:  ParseBBCode(dto.Content, imgBase),
		Comments: replies,
	}, nil
}
