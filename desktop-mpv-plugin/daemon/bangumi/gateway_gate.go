package bangumi

import (
	"context"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	gatewayRequestInterval   = 275 * time.Millisecond
	gatewayDefaultRetryAfter = 30 * time.Second
	gatewayMaxRetryAfter     = 60 * time.Second
)

// GatewayRequestGate mirrors Kotlin BangumiGatewayRequestGate:
// process-wide 275ms pacing + shared Retry-After backoff on HTTP 429.
type GatewayRequestGate struct {
	mu            sync.Mutex
	nextRequestAt time.Time
}

var sharedGatewayGate = &GatewayRequestGate{}

func (g *GatewayRequestGate) AwaitSlot(ctx context.Context) error {
	for {
		g.mu.Lock()
		now := time.Now()
		wait := g.nextRequestAt.Sub(now)
		if wait <= 0 {
			g.nextRequestAt = now.Add(gatewayRequestInterval)
			g.mu.Unlock()
			return nil
		}
		g.mu.Unlock()

		timer := time.NewTimer(wait)
		select {
		case <-ctx.Done():
			timer.Stop()
			return ctx.Err()
		case <-timer.C:
		}
	}
}

func (g *GatewayRequestGate) RecordRateLimit(retryAfterHeader string) {
	sec := int64(gatewayDefaultRetryAfter / time.Second)
	if parsed, err := strconv.ParseInt(strings.TrimSpace(retryAfterHeader), 10, 64); err == nil {
		sec = parsed
	}
	if sec < 1 {
		sec = 1
	}
	if sec > int64(gatewayMaxRetryAfter/time.Second) {
		sec = int64(gatewayMaxRetryAfter / time.Second)
	}
	deadline := time.Now().Add(time.Duration(sec) * time.Second)
	g.mu.Lock()
	if deadline.After(g.nextRequestAt) {
		g.nextRequestAt = deadline
	}
	g.mu.Unlock()
}
