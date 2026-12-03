// Package guard keeps the requests to DB polite: a global rate limit for all devices together and a pause
// (growing backoff) after errors. While DB blocks the service or fails, requests are refused at once, so the app
// falls back to Transitous quickly and DB is not hammered.
package guard

import (
	"context"
	"errors"
	"sync"
	"time"

	"github.com/WayneNani/better-maps/services/db-overlay/internal/ratelimit"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/vendo"
)

// ErrBusy means the global rate limit is used up.
var ErrBusy = errors.New("upstream rate limit reached")

// PausedError means requests to DB are paused after errors.
type PausedError struct {
	Until  time.Time
	Reason string // "blocked", "rate_limited", "errors"
}

func (e *PausedError) Error() string { return "upstream paused (" + e.Reason + ")" }

// Config of the guard.
type Config struct {
	PerMinute float64       // requests to DB per minute, all devices together
	Burst     int           // requests at once
	MaxWait   time.Duration // wait at most this long for the rate limit, then ErrBusy
	// Pauses: the first one after the error, doubled on each further error up to the maximum.
	BlockedPause, BlockedMaxPause time.Duration // DB refused the client (OPS_BLOCKED)
	RatePause, RateMaxPause       time.Duration // HTTP 429 (Retry-After is honored if longer)
	ErrorPause, ErrorMaxPause     time.Duration // 5xx, timeouts, network errors
	ErrorThreshold                int           // consecutive errors before an error pause
	// OnPause is called (under the guard's lock, keep it short) when a pause starts, e.g. to log it.
	OnPause func(reason string, d time.Duration)
}

// DefaultConfig returns the production settings. db-vendo-client reports a limit of about 60 requests per minute
// per IP; this stays well below.
func DefaultConfig() Config {
	return Config{PerMinute: 30, Burst: 10, MaxWait: 2 * time.Second,
		BlockedPause: time.Hour, BlockedMaxPause: 12 * time.Hour,
		RatePause: time.Minute, RateMaxPause: 15 * time.Minute,
		ErrorPause: 30 * time.Second, ErrorMaxPause: 10 * time.Minute, ErrorThreshold: 3}
}

// Guard is safe for concurrent use.
type Guard struct {
	cfg     Config
	now     func() time.Time
	sleep   func(context.Context, time.Duration) error
	limiter *ratelimit.Limiter

	mu          sync.Mutex
	pausedUntil time.Time
	reason      string
	pause       time.Duration // last pause, for doubling
	consecutive int
	requests    uint64
	failures    uint64
	lastSuccess time.Time
}

// New returns a guard. now may be nil (time.Now).
func New(cfg Config, now func() time.Time) *Guard {
	if now == nil {
		now = time.Now
	}
	return &Guard{cfg: cfg, now: now, sleep: sleepCtx, limiter: ratelimit.New(cfg.PerMinute/60, cfg.Burst, now)}
}

func sleepCtx(ctx context.Context, d time.Duration) error {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-t.C:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// Do runs fn (one request to DB) if the guard allows it and records its outcome.
func (g *Guard) Do(ctx context.Context, fn func(context.Context) error) error {
	if err := g.admit(ctx); err != nil {
		return err
	}
	err := fn(ctx)
	g.record(ctx, err)
	return err
}

func (g *Guard) admit(ctx context.Context) error {
	g.mu.Lock()
	if now := g.now(); now.Before(g.pausedUntil) {
		err := &PausedError{Until: g.pausedUntil, Reason: g.reason}
		g.mu.Unlock()
		return err
	}
	g.mu.Unlock()
	ok, wait := g.limiter.Allow("db")
	if ok {
		return nil
	}
	if wait > g.cfg.MaxWait {
		return ErrBusy
	}
	if err := g.sleep(ctx, wait); err != nil {
		return err
	}
	if ok, _ := g.limiter.Allow("db"); !ok {
		return ErrBusy
	}
	return nil
}

func (g *Guard) record(ctx context.Context, err error) {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.requests++
	now := g.now()
	if err == nil {
		g.consecutive = 0
		g.pause = 0
		g.reason = ""
		g.lastSuccess = now
		return
	}
	// The caller gave up (e.g. the app closed the view): no statement about DB.
	if ctx.Err() != nil && errors.Is(err, ctx.Err()) {
		return
	}
	var status *vendo.StatusError
	if errors.As(err, &status) && !status.Temporary() {
		// DB does not accept this request (4xx, "FATAL"); other requests may work.
		return
	}
	g.failures++
	var rate *vendo.RateLimitedError
	switch {
	case errors.Is(err, vendo.ErrBlocked):
		g.startPause(now, "blocked", g.cfg.BlockedPause, g.cfg.BlockedMaxPause, 0)
	case errors.As(err, &rate):
		g.startPause(now, "rate_limited", g.cfg.RatePause, g.cfg.RateMaxPause, rate.RetryAfter)
	default:
		g.consecutive++
		if g.consecutive >= g.cfg.ErrorThreshold {
			g.startPause(now, "errors", g.cfg.ErrorPause, g.cfg.ErrorMaxPause, 0)
		}
	}
}

func (g *Guard) startPause(now time.Time, reason string, first, max, atLeast time.Duration) {
	d := first
	if g.reason == reason && g.pause > 0 {
		d = g.pause * 2
	}
	if d > max {
		d = max
	}
	if atLeast > d {
		d = atLeast
	}
	g.pause = d
	g.reason = reason
	g.pausedUntil = now.Add(d)
	if g.cfg.OnPause != nil {
		g.cfg.OnPause(reason, d)
	}
}

// Status is the state for the status endpoint.
type Status struct {
	State       string     `json:"state"` // "ok" or "paused"
	Reason      string     `json:"reason,omitempty"`
	PausedUntil *time.Time `json:"pausedUntil,omitempty"`
	Requests    uint64     `json:"requests"`
	Failures    uint64     `json:"failures"`
	LastSuccess *time.Time `json:"lastSuccess,omitempty"`
}

// Status returns the current state.
func (g *Guard) Status() Status {
	g.mu.Lock()
	defer g.mu.Unlock()
	s := Status{State: "ok", Requests: g.requests, Failures: g.failures}
	if g.now().Before(g.pausedUntil) {
		until := g.pausedUntil
		s.State, s.Reason, s.PausedUntil = "paused", g.reason, &until
	}
	if !g.lastSuccess.IsZero() {
		last := g.lastSuccess
		s.LastSuccess = &last
	}
	return s
}
