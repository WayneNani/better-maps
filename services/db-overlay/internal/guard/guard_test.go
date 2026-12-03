package guard

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/WayneNani/better-maps/services/db-overlay/internal/vendo"
)

type clock struct{ t time.Time }

func (c *clock) now() time.Time { return c.t }

func newGuard(cfg Config) (*Guard, *clock) {
	clk := &clock{t: time.Unix(1_000_000, 0)}
	g := New(cfg, clk.now)
	g.sleep = func(_ context.Context, d time.Duration) error { clk.t = clk.t.Add(d); return nil }
	return g, clk
}

func ok(context.Context) error { return nil }

func fail(err error) func(context.Context) error { return func(context.Context) error { return err } }

func TestRateLimit(t *testing.T) {
	cfg := DefaultConfig()
	cfg.PerMinute, cfg.Burst, cfg.MaxWait = 60, 2, 1500*time.Millisecond
	g, clk := newGuard(cfg)
	for i := 0; i < 2; i++ {
		if err := g.Do(context.Background(), ok); err != nil {
			t.Fatal(err)
		}
	}
	// The third request waits one second (fake sleep).
	start := clk.t
	if err := g.Do(context.Background(), ok); err != nil {
		t.Fatal(err)
	}
	if waited := clk.t.Sub(start); waited != time.Second {
		t.Errorf("waited %v", waited)
	}
	cfg.MaxWait = 100 * time.Millisecond
	g, _ = newGuard(cfg)
	g.Do(context.Background(), ok)
	g.Do(context.Background(), ok)
	if err := g.Do(context.Background(), ok); !errors.Is(err, ErrBusy) {
		t.Errorf("expected busy, got %v", err)
	}
}

func TestBlockedPausesAndDoubles(t *testing.T) {
	cfg := DefaultConfig()
	var pauses []time.Duration
	cfg.OnPause = func(reason string, d time.Duration) { pauses = append(pauses, d) }
	g, clk := newGuard(cfg)
	defer func() {
		if len(pauses) != 3 || pauses[0] != time.Hour || pauses[1] != 2*time.Hour || pauses[2] != time.Hour {
			t.Errorf("pauses %v", pauses)
		}
	}()
	called := 0
	count := func(context.Context) error { called++; return nil }
	if err := g.Do(context.Background(), fail(vendo.ErrBlocked)); !errors.Is(err, vendo.ErrBlocked) {
		t.Fatal(err)
	}
	var paused *PausedError
	if err := g.Do(context.Background(), count); !errors.As(err, &paused) || paused.Reason != "blocked" || called != 0 {
		t.Fatalf("expected pause, got %v (called %d)", err, called)
	}
	if paused.Until.Sub(clk.t) != time.Hour {
		t.Errorf("pause %v", paused.Until.Sub(clk.t))
	}
	if s := g.Status(); s.State != "paused" || s.Reason != "blocked" || s.Failures != 1 {
		t.Errorf("status %+v", s)
	}
	clk.t = clk.t.Add(time.Hour)
	g.Do(context.Background(), fail(vendo.ErrBlocked))
	if s := g.Status(); s.PausedUntil.Sub(clk.t) != 2*time.Hour {
		t.Errorf("second pause %v", s.PausedUntil.Sub(clk.t))
	}
	// Success resets.
	clk.t = clk.t.Add(2 * time.Hour)
	if err := g.Do(context.Background(), count); err != nil || called != 1 {
		t.Fatal(err)
	}
	g.Do(context.Background(), fail(vendo.ErrBlocked))
	if s := g.Status(); s.PausedUntil.Sub(clk.t) != time.Hour || s.LastSuccess == nil {
		t.Errorf("after reset %+v", s)
	}
}

func TestBlockedPauseIsCapped(t *testing.T) {
	g, clk := newGuard(DefaultConfig())
	for i := 0; i < 10; i++ {
		g.Do(context.Background(), fail(vendo.ErrBlocked))
		clk.t = *g.Status().PausedUntil
	}
	g.Do(context.Background(), fail(vendo.ErrBlocked))
	if d := g.Status().PausedUntil.Sub(clk.t); d != 12*time.Hour {
		t.Errorf("pause %v", d)
	}
}

func TestRateLimitedHonorsRetryAfter(t *testing.T) {
	g, clk := newGuard(DefaultConfig())
	g.Do(context.Background(), fail(&vendo.RateLimitedError{RetryAfter: 5 * time.Minute}))
	if d := g.Status().PausedUntil.Sub(clk.t); d != 5*time.Minute {
		t.Errorf("pause %v", d)
	}
	clk.t = clk.t.Add(5 * time.Minute)
	g.Do(context.Background(), fail(&vendo.RateLimitedError{}))
	if d := g.Status().PausedUntil.Sub(clk.t); d != 10*time.Minute {
		t.Errorf("doubled pause %v", d)
	}
}

func TestErrorsPauseAfterThreshold(t *testing.T) {
	g, clk := newGuard(DefaultConfig())
	boom := errors.New("connection reset")
	for i := 0; i < 2; i++ {
		g.Do(context.Background(), fail(boom))
		if g.Status().State != "ok" {
			t.Fatalf("paused after %d errors", i+1)
		}
	}
	g.Do(context.Background(), fail(&vendo.StatusError{Status: 503}))
	if s := g.Status(); s.State != "paused" || s.Reason != "errors" || s.PausedUntil.Sub(clk.t) != 30*time.Second {
		t.Errorf("status %+v", s)
	}
}

func TestRequestErrorsDoNotPause(t *testing.T) {
	g, _ := newGuard(DefaultConfig())
	for i := 0; i < 10; i++ {
		g.Do(context.Background(), fail(&vendo.StatusError{Status: 500, Code: "FATAL"}))
		g.Do(context.Background(), fail(&vendo.StatusError{Status: 400}))
	}
	if s := g.Status(); s.State != "ok" || s.Failures != 0 || s.Requests != 20 {
		t.Errorf("status %+v", s)
	}
}

func TestCancelledCallerDoesNotCount(t *testing.T) {
	g, _ := newGuard(DefaultConfig())
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	for i := 0; i < 5; i++ {
		g.Do(ctx, func(ctx context.Context) error { return ctx.Err() })
	}
	if s := g.Status(); s.State != "ok" || s.Failures != 0 {
		t.Errorf("status %+v", s)
	}
}
