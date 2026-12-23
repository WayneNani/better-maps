package source

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"testing"
	"time"

	"github.com/WayneNani/better-maps/services/traff-server/internal/store"
	"github.com/WayneNani/better-maps/services/traff-server/internal/traff"
)

func quiet() *slog.Logger { return slog.New(slog.NewTextHandler(io.Discard, nil)) }

// last_success must not look fresh while a source only repeats old data.
func TestLastSuccessOnlyOnSuccess(t *testing.T) {
	st := store.New(30*time.Minute, time.Hour)
	a := &fakeSource{name: "a", results: []result{
		{msgs: []traff.Message{msg("a:1")}},
		{msgs: []traff.Message{msg("a:1")}, err: errors.New("3 of 3 requests failed")},
	}}
	r := NewRunner(st, 5*time.Minute, quiet(), a)
	t0 := time.Date(2026, 12, 23, 8, 0, 0, 0, time.UTC)
	now := t0
	r.SetClock(func() time.Time { return now })
	r.RunOnce(context.Background())
	now = now.Add(5 * time.Minute)
	r.RunOnce(context.Background())
	if s := r.Status()[0]; !s.LastSuccess.Equal(t0) || !s.LastAttempt.Equal(now) || s.LastError == "" {
		t.Errorf("status after a failed fetch: %+v", s)
	}
}

// A source that fails completely keeps its messages for a while, not until their end time.
func TestFailingSourceIsClearedAfterMaxAge(t *testing.T) {
	st := store.New(30*time.Minute, time.Hour)
	longRoadworks := msg("a:1")
	t0 := time.Date(2026, 12, 23, 8, 0, 0, 0, time.UTC)
	end := traff.NewTime(t0.AddDate(0, 3, 0))
	longRoadworks.EndTime = &end
	a := &fakeSource{name: "a", results: []result{{msgs: []traff.Message{longRoadworks}}, {err: errors.New("down")}}}
	r := NewRunner(st, 5*time.Minute, quiet(), a)
	now := t0
	r.SetClock(func() time.Time { return now })
	r.RunOnce(context.Background())
	now = t0.Add(55 * time.Minute)
	r.RunOnce(context.Background())
	if n, _ := st.Counts(); n != 1 {
		t.Errorf("after 55 minutes: %d messages", n)
	}
	now = t0.Add(65 * time.Minute)
	r.RunOnce(context.Background())
	if n, cancelled := st.Counts(); n != 0 || cancelled != 1 {
		t.Errorf("after 65 minutes: %d messages, %d cancellations", n, cancelled)
	}
}

// hangingSource blocks until its context is done, like an API that accepts connections and never answers.
type hangingSource struct{ fakeSource }

func (h *hangingSource) Fetch(ctx context.Context, now time.Time) ([]traff.Message, error) {
	<-ctx.Done()
	return nil, ctx.Err()
}

func TestHangingSourceDoesNotBlockOthers(t *testing.T) {
	st := store.New(30*time.Minute, time.Hour)
	hanging := &hangingSource{fakeSource{name: "autobahn"}}
	feed := &fakeSource{name: "datex2-x", results: []result{{msgs: []traff.Message{msg("x:1")}}}}
	r := NewRunner(st, 20*time.Millisecond, quiet(), hanging, feed)
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { r.Run(ctx); close(done) }()
	defer func() { cancel(); <-done }()
	for deadline := time.Now().Add(3 * time.Second); ; time.Sleep(5 * time.Millisecond) {
		feed.mu.Lock()
		calls := feed.calls
		feed.mu.Unlock()
		if calls >= 3 && st.Get("x:1") != nil {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("feed fetched %d times while another source hangs", calls)
		}
	}
}

func TestStatusStale(t *testing.T) {
	st := store.New(30*time.Minute, time.Hour)
	partial := func(failed, total int) result {
		return result{msgs: []traff.Message{msg("a:1")}, err: &PartialError{Failed: failed, Total: total, Err: errors.New("partial")}}
	}
	a := &fakeSource{name: "a", results: []result{{err: errors.New("down")}, {err: errors.New("down")}, partial(1, 10), partial(2, 10), partial(2, 10)}}
	r := NewRunner(st, 5*time.Minute, quiet(), a)
	r.SetMaxAge(time.Hour)
	t0 := time.Date(2026, 12, 23, 8, 0, 0, 0, time.UTC)
	now := t0
	r.SetClock(func() time.Time { return now })
	if r.Status()[0].Stale {
		t.Error("stale before the first fetch")
	}
	step := func(after time.Duration, stale bool, success time.Time) {
		t.Helper()
		now = t0.Add(after)
		r.RunOnce(context.Background())
		if s := r.Status()[0]; s.Stale != stale || !s.LastSuccess.Equal(success) {
			t.Errorf("after %v: stale %v, last success %v, want %v, %v", after, s.Stale, s.LastSuccess, stale, success)
		}
	}
	step(0, false, time.Time{})
	step(31*time.Minute, true, time.Time{})             // never a success
	step(40*time.Minute, false, t0.Add(40*time.Minute)) // a tenth failed: good enough
	step(65*time.Minute, false, t0.Add(40*time.Minute)) // a fifth failed: not a success
	step(71*time.Minute, true, t0.Add(40*time.Minute))  // for more than half of the max age
	if err := partial(1, 10).err; errors.Unwrap(err).Error() != "partial" || err.Error() != "partial" {
		t.Error("PartialError hides its cause")
	}
}

// Sources run independently: a duplicate published by a lower source first is cancelled as soon as the higher
// source delivers its message, without renewing the others.
func TestLateHigherSourceSuppressesDuplicates(t *testing.T) {
	st := store.New(30*time.Minute, time.Hour)
	a := &fakeSource{name: "a", results: []result{{msgs: []traff.Message{msg("a:1")}}}}
	b := &fakeSource{name: "b", results: []result{{msgs: []traff.Message{msg("b:1"), msg("b:2")}}}}
	r := NewRunner(st, time.Minute, quiet(), a, b)
	r.SetDeduplicator(prefixDedup{})
	now := time.Date(2026, 12, 23, 8, 0, 0, 0, time.UTC)
	r.SetClock(func() time.Time { return now })
	r.fetch(context.Background(), 1)
	if n, _ := st.Counts(); n != 2 {
		t.Fatalf("%d messages before a", n)
	}
	version := st.Get("b:2").Version
	now = now.Add(20 * time.Minute)
	r.fetch(context.Background(), 0)
	if e := st.Get("b:1"); e == nil || !e.Cancelled() {
		t.Error("duplicate b:1 not cancelled")
	}
	if e := st.Get("b:2"); e == nil || e.Cancelled() || e.Version != version {
		t.Error("b:2 changed")
	}
	if s := r.Status()[1]; s.Messages != 2 || s.Duplicates != 1 || s.DuplicatesTotal != 1 {
		t.Errorf("status %+v", s)
	}
}
