package guard

import (
	"context"
	"errors"
	"testing"
	"time"
)

// One device cannot use up the budget of the others.
func TestFairShare(t *testing.T) {
	cfg := DefaultConfig() // 30 per minute, 10 at once
	cfg.MaxWait = 0
	g, clk := newGuard(cfg)
	greedy, other := WithClient(context.Background(), "greedy"), WithClient(context.Background(), "other")
	granted := func(ctx context.Context, tries int) (n int) {
		for range tries {
			if err := g.Do(ctx, ok); err == nil {
				n++
			} else if !errors.Is(err, ErrBusy) {
				t.Fatal(err)
			}
		}
		return n
	}
	// Alone, a device gets everything.
	if n := granted(greedy, 20); n != 10 {
		t.Errorf("greedy device got %d of 10 at once", n)
	}
	granted(other, 1)
	// Ten minutes of flooding: the other device asks for something every 10 seconds and always gets it.
	total := 0
	for s := range 600 {
		clk.t = clk.t.Add(time.Second)
		total += granted(greedy, 5)
		if s >= 30 && s%10 == 0 && granted(other, 1) != 1 {
			t.Fatalf("other device refused after %d s", s)
		}
	}
	// The rest (30 - 6 per minute) is not wasted.
	if total < 220 || total > 250 {
		t.Errorf("greedy device got %d requests in 10 minutes", total)
	}
}

// Alone, a device still reaches the full rate.
func TestSingleDeviceGetsTheFullRate(t *testing.T) {
	cfg := DefaultConfig()
	cfg.MaxWait = 0
	g, clk := newGuard(cfg)
	n := 0
	for range 10 {
		if g.Do(WithClient(context.Background(), "phone"), ok) == nil {
			n++
		}
	}
	if n != 10 {
		t.Errorf("%d of 10 at once", n)
	}
	for range 600 {
		clk.t = clk.t.Add(time.Second)
		if g.Do(WithClient(context.Background(), "phone"), ok) == nil {
			n++
		}
	}
	if n < 305 || n > 311 {
		t.Errorf("%d requests in 10 minutes, want about 310", n)
	}
	// Idle devices are forgotten.
	clk.t = clk.t.Add(time.Hour)
	g.Prune()
	if len(g.seen) != 0 || g.fair.Len() != 0 {
		t.Errorf("%d devices, %d buckets after an hour", len(g.seen), g.fair.Len())
	}
}

func TestSmallBurst(t *testing.T) {
	cfg := DefaultConfig()
	cfg.Burst = 1
	g, _ := newGuard(cfg)
	if err := g.Do(WithClient(context.Background(), "a"), ok); err != nil {
		t.Error(err)
	}
	if err := g.Do(WithClient(context.Background(), "a"), ok); err != nil { // waits two seconds
		t.Error(err)
	}
}
