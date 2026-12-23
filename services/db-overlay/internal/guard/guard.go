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
	limiter *ratelimit.Limiter // all devices together
	fair    *ratelimit.Limiter // per device: its fair share
	reserve float64            // what a device beyond its fair share must leave for the others

	mu          sync.Mutex
	pausedUntil time.Time
	reason      string
	pause       time.Duration // last pause, for doubling
	pauses      uint64        // pauses begun so far; tells whether a request was admitted before the current one
	consecutive int
	seen        map[string]time.Time // last request per device
	requests    uint64
	failures    uint64
	lastSuccess time.Time
}

// New returns a guard. now may be nil (time.Now).
func New(cfg Config, now func() time.Time) *Guard {
	if now == nil {
		now = time.Now
	}
	reserve := int(float64(cfg.Burst) * reservedShare)
	return &Guard{cfg: cfg, now: now, sleep: sleepCtx, limiter: ratelimit.New(cfg.PerMinute/60, cfg.Burst, now),
		fair:    ratelimit.New(cfg.PerMinute/60*(1-reservedShare), cfg.Burst-reserve, now),
		reserve: float64(reserve), seen: map[string]time.Time{}}
}

const (
	// reservedShare of the budget is kept for the other devices while there are any: a device that used up the rest
	// gets only what exceeds the reserve.
	reservedShare = 1.0 / 3
	// activeFor is how long a device counts as active after a request.
	activeFor = 2 * time.Minute
)

type clientKey struct{}

// WithClient names the device (token label) on whose behalf requests are made, for the fair sharing of the budget.
func WithClient(ctx context.Context, label string) context.Context {
	return context.WithValue(ctx, clientKey{}, label)
}

// Prune drops the state of idle devices; call it now and then.
func (g *Guard) Prune() {
	g.fair.Prune()
	g.mu.Lock()
	defer g.mu.Unlock()
	for label, t := range g.seen {
		if g.now().Sub(t) > activeFor {
			delete(g.seen, label)
		}
	}
}

// othersActive notes a request of the device and reports whether another one is active.
func (g *Guard) othersActive(label string) bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	now := g.now()
	g.seen[label] = now
	for l, t := range g.seen {
		if l != label && now.Sub(t) <= activeFor {
			return true
		}
	}
	return false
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
	admitted, err := g.admit(ctx)
	if err != nil {
		return err
	}
	err = fn(ctx)
	g.record(ctx, admitted, err)
	return err
}

// check refuses requests during a pause; else it returns the number of pauses so far.
func (g *Guard) check() (uint64, error) {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.now().Before(g.pausedUntil) {
		return 0, &PausedError{Until: g.pausedUntil, Reason: g.reason}
	}
	return g.pauses, nil
}

func (g *Guard) admit(ctx context.Context) (uint64, error) {
	if _, err := g.check(); err != nil {
		return 0, err
	}
	label, _ := ctx.Value(clientKey{}).(string)
	withinShare, _ := g.fair.Allow(label)
	take := func() (bool, time.Duration) {
		reserve := 0.0
		if g.othersActive(label) && !withinShare {
			reserve = g.reserve
		}
		return g.limiter.AllowAbove("db", reserve)
	}
	ok, wait := take()
	if !ok {
		if wait > g.cfg.MaxWait {
			return 0, ErrBusy
		}
		if err := g.sleep(ctx, wait); err != nil {
			return 0, err
		}
		if ok, _ := take(); !ok {
			return 0, ErrBusy
		}
	}
	// A pause may have begun while waiting.
	return g.check()
}

// record takes the outcome of a request into account. Requests admitted before the current pause began (admitted is
// not the current number of pauses) say nothing about what comes after it: they neither double the pause nor end it,
// but they may still ask for a longer one.
func (g *Guard) record(ctx context.Context, admitted uint64, err error) {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.requests++
	now := g.now()
	late := admitted != g.pauses
	if err == nil && late {
		g.lastSuccess = now
		return
	}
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
	case late && errors.Is(err, vendo.ErrBlocked):
		if g.reason != "blocked" {
			g.extendPause(now, "blocked", g.cfg.BlockedPause)
		}
	case late && errors.As(err, &rate):
		g.extendPause(now, "rate_limited", rate.RetryAfter)
	case late:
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
	g.setPause(now, reason, d)
}

// extendPause pauses for d from now on if the current pause ends earlier.
func (g *Guard) extendPause(now time.Time, reason string, d time.Duration) {
	if now.Add(d).After(g.pausedUntil) {
		g.setPause(now, reason, d)
	}
}

func (g *Guard) setPause(now time.Time, reason string, d time.Duration) {
	g.pause = d
	g.reason = reason
	g.pausedUntil = now.Add(d)
	g.pauses++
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
