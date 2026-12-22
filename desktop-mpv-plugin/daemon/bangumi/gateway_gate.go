package bangumi

import (
	"context"
	"fmt"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	gatewayRequestInterval          = 275 * time.Millisecond
	gatewayDefaultRetryAfter        = 30 * time.Second
	gatewayMaxRetryAfter            = 60 * time.Second
	gatewaySevereRateLimitThreshold = 15 * time.Second
	gatewayCircuitFailureThreshold  = 2
	gatewayCircuitOpenDuration      = 5 * time.Minute
)

// RateLimitError wraps ErrRateLimited with the remaining backoff window in seconds.
type RateLimitError struct {
	RemainingSec int64
}

func (e *RateLimitError) Error() string {
	if e.RemainingSec > 0 {
		return fmt.Sprintf("bangumi HTTP 429 (retry after %ds)", e.RemainingSec)
	}
	return ErrRateLimited.Error()
}

func (e *RateLimitError) Unwrap() error {
	return ErrRateLimited
}

// GatewayRequestGate mirrors Kotlin BangumiGatewayRequestGate:
// - pacingDeadline enforces 275ms spacing between normal requests (blocking sleep)
// - rateLimitDeadline causes immediate fail-fast RateLimitError instead of hanging 30-60s
// - dual independent 5-min circuit breakers: gatewayCircuitOpenUntil & officialBridgeCooldownUntil.
type GatewayRequestGate struct {
	mu                          sync.Mutex
	nowFunc                     func() time.Time
	pacingDeadline              time.Time
	rateLimitDeadline           time.Time
	consecutiveGatewayFailures  int
	gatewayCircuitOpenUntil     time.Time
	officialBridgeCooldownUntil time.Time
}

var sharedGatewayGate = &GatewayRequestGate{nowFunc: time.Now}

func (g *GatewayRequestGate) now() time.Time {
	if g.nowFunc != nil {
		return g.nowFunc()
	}
	return time.Now()
}

func (g *GatewayRequestGate) AwaitSlot(ctx context.Context) error {
	for {
		g.mu.Lock()
		now := g.now()
		if rem := g.rateLimitDeadline.Sub(now); rem > 0 {
			sec := int64((rem + time.Second - 1) / time.Second)
			if sec < 1 {
				sec = 1
			}
			g.mu.Unlock()
			return &RateLimitError{RemainingSec: sec}
		}
		wait := g.pacingDeadline.Sub(now)
		if wait <= 0 {
			g.pacingDeadline = now.Add(gatewayRequestInterval)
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

func (g *GatewayRequestGate) RecordRateLimit(retryAfterHeader string) int64 {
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
	dur := time.Duration(sec) * time.Second
	g.mu.Lock()
	now := g.now()
	deadline := now.Add(dur)
	if deadline.After(g.rateLimitDeadline) {
		g.rateLimitDeadline = deadline
	}
	if dur >= gatewaySevereRateLimitThreshold {
		openUntil := now.Add(gatewayCircuitOpenDuration)
		if openUntil.After(g.gatewayCircuitOpenUntil) {
			g.gatewayCircuitOpenUntil = openUntil
		}
	}
	g.mu.Unlock()
	return sec
}

func (g *GatewayRequestGate) RecordGatewaySuccess() {
	g.mu.Lock()
	g.consecutiveGatewayFailures = 0
	g.mu.Unlock()
}

func (g *GatewayRequestGate) RecordGatewayFailure() bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.consecutiveGatewayFailures++
	if g.consecutiveGatewayFailures >= gatewayCircuitFailureThreshold {
		openUntil := g.now().Add(gatewayCircuitOpenDuration)
		if openUntil.After(g.gatewayCircuitOpenUntil) {
			g.gatewayCircuitOpenUntil = openUntil
		}
		g.consecutiveGatewayFailures = 0
		return true
	}
	return false
}

func (g *GatewayRequestGate) IsGatewayCircuitOpen() bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.now().Before(g.gatewayCircuitOpenUntil)
}

func (g *GatewayRequestGate) RecordOfficialBridgeFailure() {
	g.mu.Lock()
	openUntil := g.now().Add(gatewayCircuitOpenDuration)
	if openUntil.After(g.officialBridgeCooldownUntil) {
		g.officialBridgeCooldownUntil = openUntil
	}
	g.mu.Unlock()
}

func (g *GatewayRequestGate) IsOfficialBridgeOnCooldown() bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.now().Before(g.officialBridgeCooldownUntil)
}

func ResetSharedGatewayGateForTest(nowFn func() time.Time) {
	sharedGatewayGate.mu.Lock()
	defer sharedGatewayGate.mu.Unlock()
	if nowFn == nil {
		sharedGatewayGate.nowFunc = time.Now
	} else {
		sharedGatewayGate.nowFunc = nowFn
	}
	sharedGatewayGate.pacingDeadline = time.Time{}
	sharedGatewayGate.rateLimitDeadline = time.Time{}
	sharedGatewayGate.consecutiveGatewayFailures = 0
	sharedGatewayGate.gatewayCircuitOpenUntil = time.Time{}
	sharedGatewayGate.officialBridgeCooldownUntil = time.Time{}
}

func SharedGatewayGate() *GatewayRequestGate {
	return sharedGatewayGate
}
