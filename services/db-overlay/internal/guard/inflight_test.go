package guard

import (
	"context"
	"errors"
	"sync"
	"testing"
	"time"

	"github.com/WayneNani/better-maps/services/db-overlay/internal/vendo"
)

// inFlight starts a request for every outcome, waits until all of them are under way and then lets them finish one
// after the other with their outcomes.
func inFlight(t *testing.T, g *Guard, outcomes ...error) {
	t.Helper()
	release := make([]chan struct{}, len(outcomes))
	done := make([]chan struct{}, len(outcomes))
	var started sync.WaitGroup
	for i, err := range outcomes {
		release[i], done[i] = make(chan struct{}), make(chan struct{})
		started.Add(1)
		go func() {
			defer close(done[i])
			g.Do(context.Background(), func(context.Context) error {
				started.Done()
				<-release[i]
				return err
			})
		}()
	}
	all := make(chan struct{})
	go func() { started.Wait(); close(all) }()
	select {
	case <-all:
	case <-time.After(2 * time.Second):
		t.Fatalf("not all requests were admitted: %+v", g.Status())
	}
	for i := range outcomes {
		close(release[i])
		<-done[i]
	}
}

func pauseLeft(g *Guard, clk *clock) time.Duration {
	if s := g.Status(); s.PausedUntil != nil {
		return s.PausedUntil.Sub(clk.t)
	}
	return 0
}

// Requests that were already under way when the pause began are not further refusals by DB.
func TestParallelFailuresPauseOnce(t *testing.T) {
	g, clk := newGuard(DefaultConfig())
	b := vendo.ErrBlocked
	inFlight(t, g, b, b, b, b, b)
	if d := pauseLeft(g, clk); d != time.Hour {
		t.Errorf("first pause after 5 parallel failures: %v", d)
	}
	if s := g.Status(); s.Failures != 5 || s.Requests != 5 {
		t.Errorf("status %+v", s)
	}
	// DB still blocks after the pause: that doubles it, once.
	clk.t = clk.t.Add(time.Hour)
	inFlight(t, g, b, b, b)
	if d := pauseLeft(g, clk); d != 2*time.Hour {
		t.Errorf("second pause %v", d)
	}
}

// A late success does not take back the pause or its doubling.
func TestLateSuccessKeepsThePause(t *testing.T) {
	g, clk := newGuard(DefaultConfig())
	inFlight(t, g, vendo.ErrBlocked, nil)
	if d := pauseLeft(g, clk); d != time.Hour {
		t.Errorf("pause %v", d)
	}
	clk.t = clk.t.Add(time.Hour)
	g.Do(context.Background(), fail(vendo.ErrBlocked))
	if d := pauseLeft(g, clk); d != 2*time.Hour {
		t.Errorf("second pause %v", d)
	}
}

// A late answer may still ask for a longer pause than the current one: a block during a short pause, or a longer
// Retry-After.
func TestLateFailureMayExtendThePause(t *testing.T) {
	g, clk := newGuard(DefaultConfig())
	inFlight(t, g, &vendo.RateLimitedError{}, vendo.ErrBlocked, vendo.ErrBlocked)
	if s := g.Status(); s.Reason != "blocked" || pauseLeft(g, clk) != time.Hour {
		t.Errorf("block during a rate limit pause: %+v", s)
	}
	g, clk = newGuard(DefaultConfig())
	inFlight(t, g, &vendo.RateLimitedError{RetryAfter: 2 * time.Minute}, &vendo.RateLimitedError{RetryAfter: 5 * time.Minute},
		&vendo.RateLimitedError{RetryAfter: 3 * time.Minute})
	if d := pauseLeft(g, clk); d != 5*time.Minute {
		t.Errorf("longest Retry-After: %v", d)
	}
	g, clk = newGuard(DefaultConfig())
	inFlight(t, g, vendo.ErrBlocked, &vendo.RateLimitedError{RetryAfter: 5 * time.Minute})
	if s := g.Status(); s.Reason != "blocked" || pauseLeft(g, clk) != time.Hour {
		t.Errorf("rate limit during a block: %+v", s)
	}
}

// A request waiting for the rate limit is not sent when a pause began in the meantime.
func TestPauseDuringRateLimitWait(t *testing.T) {
	cfg := DefaultConfig()
	cfg.PerMinute, cfg.Burst = 60, 1
	g, clk := newGuard(cfg)
	g.sleep = func(_ context.Context, d time.Duration) error {
		clk.t = clk.t.Add(d)
		g.mu.Lock()
		g.pausedUntil, g.reason = g.now().Add(time.Hour), "blocked"
		g.mu.Unlock()
		return nil
	}
	g.Do(context.Background(), ok)
	called := false
	err := g.Do(context.Background(), func(context.Context) error { called = true; return nil })
	var paused *PausedError
	if called || !errors.As(err, &paused) {
		t.Errorf("request sent during a pause (err %v)", err)
	}
}
