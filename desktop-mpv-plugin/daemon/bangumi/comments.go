package bangumi

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"

	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/config"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/dandan"
	"github.com/beingnoability/uvuplayer/desktop-mpv-plugin/daemon/security"
)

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
	officialBase  string
	nextBase      string
	imageBase     string
	gatewayMode   bool
	gatewayAPIKey string
	allowInsecure bool
	httpClient    *http.Client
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
		officialBase:  officialBase,
		nextBase:      nextBase,
		imageBase:     imageBase,
		gatewayMode:   isGateway,
		gatewayAPIKey: apiKey,
		allowInsecure: cfg.DanmakuAllowInsecureHTTP,
		httpClient:    config.BuildHTTPClient(timeout, cfg.NetworkProxyURL),
	}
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

func (c *HTTPCommentClient) getJSON(ctx context.Context, fullURL string, limit int64) ([]byte, error) {
	if err := dandan.ValidateEndpointURL(fullURL, c.allowInsecure); err != nil {
		return nil, err
	}
	if c.gatewayMode {
		if err := sharedGatewayGate.AwaitSlot(ctx); err != nil {
			return nil, err
		}
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, fullURL, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json")
	if c.gatewayMode {
		req.Header.Set("User-Agent", security.GatewayUserAgent())
	} else {
		req.Header.Set("User-Agent", config.DefaultUserAgent)
	}
	if c.gatewayMode && c.gatewayAPIKey != "" {
		req.Header.Set("X-API-Key", c.gatewayAPIKey)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusTooManyRequests {
		if c.gatewayMode {
			sharedGatewayGate.RecordRateLimit(resp.Header.Get("Retry-After"))
		}
		return nil, ErrRateLimited
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("bangumi HTTP %d for %s", resp.StatusCode, fullURL)
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if err != nil {
		return nil, err
	}
	if int64(len(raw)) > limit {
		return nil, fmt.Errorf("bangumi response exceeded %d bytes", limit)
	}
	return raw, nil
}

func (c *HTTPCommentClient) ResolveEpisodes(ctx context.Context, subjectID int64) ([]EpisodeRef, error) {
	if subjectID <= 0 {
		return nil, nil
	}
	var out []EpisodeRef
	offset := 0
	for page := 0; page < 10; page++ {
		url := fmt.Sprintf("%s/v0/episodes?subject_id=%d&limit=200&offset=%d", c.officialBase, subjectID, offset)
		if c.gatewayMode {
			url = fmt.Sprintf("%s/e/%d?type=-1&limit=100&offset=%d", c.officialBase, subjectID, offset)
		}
		raw, err := c.getJSON(ctx, url, 2*1024*1024)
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
}

func (c *HTTPCommentClient) GetEpisodeComments(ctx context.Context, episodeID int64) ([]EpisodeCommentThread, error) {
	if episodeID <= 0 {
		return nil, nil
	}
	url := fmt.Sprintf("%s/episodes/%d/comments", c.nextBase, episodeID)
	if c.gatewayMode {
		url = fmt.Sprintf("%s/ec/%d", c.officialBase, episodeID)
	}
	raw, err := c.getJSON(ctx, url, 4*1024*1024)
	if err != nil {
		return nil, err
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
				Content:   ParseBBCode(r.Content, c.imageBase),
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
			Content:       ParseBBCode(item.Content, c.imageBase),
			Replies:       replies,
			ReactionCount: reactCount,
		})
	}
	return out, nil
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
	url := fmt.Sprintf("%s/subjects/%d/reviews?limit=%d&offset=%d", c.nextBase, subjectID, limit, offset)
	if c.gatewayMode {
		url = fmt.Sprintf("%s/rv/%d?limit=%d&offset=%d", c.officialBase, subjectID, limit, offset)
	}
	raw, err := c.getJSON(ctx, url, 2*1024*1024)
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
	url := fmt.Sprintf("%s/blogs/%d", c.nextBase, blogID)
	if c.gatewayMode {
		url = fmt.Sprintf("%s/rd/%d", c.officialBase, blogID)
	}
	raw, err := c.getJSON(ctx, url, 2*1024*1024)
	if err != nil {
		return nil, err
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
	commentsURL := fmt.Sprintf("%s/blogs/%d/comments", c.nextBase, blogID)
	if c.gatewayMode {
		commentsURL = fmt.Sprintf("%s/rdc/%d", c.officialBase, blogID)
	}
	commentsRaw, cerr := c.getJSON(ctx, commentsURL, 2*1024*1024)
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
						Content:   ParseBBCode(cd.Content, c.imageBase),
					})
				}
			}
		}
	}
	return &ReviewDetail{
		BlogID:   dto.ID,
		Title:    dto.Title,
		Author:   resolveAuthorName(dto.User, nil, dto.UID),
		Content:  ParseBBCode(dto.Content, c.imageBase),
		Comments: replies,
	}, nil
}
