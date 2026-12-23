// Package source defines the interface for traffic data sources and a runner that fetches them
// periodically into the message store.
//
// New sources (DATEX II from Mobilithek, crowd-sourced congestion data, ...) implement Source and
// are registered with a Runner. Each source owns the message IDs it produces; IDs should carry a
// source-specific prefix (e.g. "de.autobahn.warning:...") so that they never collide.
//
// The order of registration is the priority: with a Deduplicator, a message is dropped if it
// duplicates an active message of a source registered earlier.
package source

import (
	"context"
	"errors"
	"log/slog"
	"maps"
	"slices"
	"sync"
	"time"

	"github.com/WayneNani/better-maps/services/traff-server/internal/store"
	"github.com/WayneNani/better-maps/services/traff-server/internal/traff"
)

// Source produces TraFF messages.
type Source interface {
	// Name is a short, stable identifier of the source, e.g. "autobahn".
	Name() string
	// Coverage returns the area for which the source supplies data. An empty result means that
	// the coverage is unknown or global.
	Coverage() []traff.BBox
	// Fetch returns the complete set of messages currently known to the source. A non-nil error
	// together with a nil slice means that the fetch failed completely and the previous snapshot
	// should be kept. A non-nil error together with a non-nil slice reports a partial failure;
	// the slice is still used as the new snapshot. Such a fetch counts as a success only if the
	// error is a PartialError that is MostlyComplete.
	Fetch(ctx context.Context, now time.Time) ([]traff.Message, error)
}

// PartialError reports that some of the requests of a fetch failed.
type PartialError struct {
	Failed, Total int
	Err           error
}

func (e *PartialError) Error() string { return e.Err.Error() }

// Unwrap returns the cause.
func (e *PartialError) Unwrap() error { return e.Err }

// MostlyComplete reports whether at most a tenth of the requests failed.
func (e *PartialError) MostlyComplete() bool { return e.Failed*10 <= e.Total }

// succeeded reports whether a fetch with the result err delivered (mostly) current data.
func succeeded(err error) bool {
	var pe *PartialError
	return err == nil || (errors.As(err, &pe) && pe.MostlyComplete())
}

// DetailsReporter is implemented by sources that report additional counters (e.g. skipped
// records by reason). The counters appear in Status.Details.
type DetailsReporter interface {
	Details() map[string]int
}

// IntervalSource is implemented by sources that are fetched at their own interval instead of
// the poll interval of the runner (e.g. the crowd source, whose data changes every few minutes).
type IntervalSource interface {
	// Interval returns the fetch interval; a non-positive value selects the runner's interval.
	Interval() time.Duration
}

// Deduplicator removes messages that duplicate messages of other sources.
type Deduplicator interface {
	// Filter returns the messages of msgs that do not duplicate a message in ref, and for each
	// dropped message the ID of the message it duplicates.
	Filter(msgs, ref []traff.Message) (kept []traff.Message, suppressed map[string]string)
}

// Status describes the outcome of the latest fetch of a source.
type Status struct {
	Name        string    `json:"name"`
	LastAttempt time.Time `json:"last_attempt"`
	// LastSuccess is the start of the last fetch that delivered (mostly) current data. A fetch
	// that only repeated older data does not count.
	LastSuccess time.Time `json:"last_success"`
	LastError   string    `json:"last_error,omitempty"`
	// Messages is the number of messages the source delivered in its last fetch with a result,
	// including duplicates.
	Messages int `json:"messages"`
	// Stale is set when the last success is too long ago (see Runner.SetMaxAge), or when there was
	// none since the start for as long.
	Stale bool `json:"stale"`
	// Duplicates is the number of messages of the last fetch with a result that were suppressed
	// as duplicates of a source with higher priority; DuplicatesTotal sums up all fetches.
	Duplicates      int            `json:"duplicates"`
	DuplicatesTotal int            `json:"duplicates_total"`
	Details         map[string]int `json:"details,omitempty"`
}

// Runner periodically fetches all sources into a store.
type Runner struct {
	store    *store.Store
	sources  []Source
	interval time.Duration
	now      func() time.Time
	log      *slog.Logger
	dedup    Deduplicator
	maxAge   time.Duration

	applyMu sync.Mutex // one source at a time compares with the others and changes the store

	mu      sync.Mutex
	status  map[string]*Status
	started time.Time // first fetch
}

// DefaultMaxAge is the age after which the data of a failing source is dropped.
const DefaultMaxAge = time.Hour

// NewRunner creates a runner.
func NewRunner(st *store.Store, interval time.Duration, log *slog.Logger, sources ...Source) *Runner {
	r := &Runner{store: st, sources: sources, interval: interval, now: time.Now, log: log, maxAge: DefaultMaxAge,
		status: map[string]*Status{}}
	for _, s := range sources {
		r.status[s.Name()] = &Status{Name: s.Name()}
	}
	return r
}

// maxLoggedDuplicates limits the debug output per fetch.
const maxLoggedDuplicates = 20

// SetClock replaces the clock (for tests). It must be called before Run.
func (r *Runner) SetClock(now func() time.Time) { r.now = now }

// SetDeduplicator enables the merge step; nil disables it. It must be called before Run.
func (r *Runner) SetDeduplicator(d Deduplicator) { r.dedup = d }

// SetMaxAge sets how long the messages of a source are kept while its fetches fail completely
// (sources that deliver partial results drop old parts themselves). After half of that time, but
// at least three fetch intervals, the source counts as stale. It must be called before Run.
func (r *Runner) SetMaxAge(d time.Duration) { r.maxAge = d }

// Coverage returns the union of the coverage lists of all sources. If any source has global
// coverage, the result is empty (global).
func (r *Runner) Coverage() []traff.BBox {
	var res []traff.BBox
	for _, s := range r.sources {
		c := s.Coverage()
		if len(c) == 0 {
			return nil
		}
		res = append(res, c...)
	}
	return res
}

// RunOnce fetches every source once and updates the store. Sources are fetched one after the
// other in priority order; an error in one source does not affect the others.
func (r *Runner) RunOnce(ctx context.Context) {
	for i := range r.sources {
		r.fetch(ctx, i)
	}
	r.store.Purge(r.now())
}

// fetch fetches source i, applies the duplicate suppression and stores the result.
func (r *Runner) fetch(ctx context.Context, i int) {
	s := r.sources[i]
	start := r.now()
	r.mu.Lock()
	if r.started.IsZero() {
		r.started = start
	}
	r.mu.Unlock()
	msgs, err := s.Fetch(ctx, start)
	if ctx.Err() != nil {
		return // shutting down
	}
	r.applyMu.Lock()
	defer r.applyMu.Unlock()
	total := len(msgs)
	dups := 0
	if msgs != nil && r.dedup != nil && i > 0 {
		var suppressed map[string]string
		msgs, suppressed = r.dedup.Filter(msgs, r.activeMessages(r.sources[:i]))
		dups = len(suppressed)
		if dups > 0 && r.log.Enabled(ctx, slog.LevelDebug) {
			ids := slices.Sorted(maps.Keys(suppressed))
			for _, id := range ids[:min(len(ids), maxLoggedDuplicates)] {
				r.log.Debug("duplicate suppressed", "source", s.Name(), "id", id, "duplicate_of", suppressed[id])
			}
		}
	}
	r.mu.Lock()
	st := r.status[s.Name()]
	st.LastAttempt = start
	if err != nil {
		st.LastError = err.Error()
	} else {
		st.LastError = ""
	}
	if succeeded(err) {
		st.LastSuccess = start
	}
	expired := msgs == nil && st.Messages > 0 && start.Sub(st.LastSuccess) > r.maxAge
	if expired {
		st.Messages, st.Duplicates = 0, 0
	}
	if msgs != nil {
		st.Messages = total
		st.Duplicates = dups
		st.DuplicatesTotal += dups
	}
	if dr, ok := s.(DetailsReporter); ok {
		st.Details = dr.Details()
	}
	r.mu.Unlock()
	if msgs == nil {
		if expired {
			n := r.store.Replace(s.Name(), nil, r.now()).Cancelled
			r.log.Warn("source fetch failed, previous data is too old, dropped", "source", s.Name(), "cancelled", n, "err", err)
		} else if err != nil {
			r.log.Warn("source fetch failed, keeping previous data", "source", s.Name(), "err", err)
		}
		return
	}
	stats := r.store.Replace(s.Name(), msgs, r.now())
	r.suppressLower(i)
	attrs := []any{"source", s.Name(), "messages", total, "duplicates", dups, "new", stats.New, "changed", stats.Changed,
		"renewed", stats.Renewed, "cancelled", stats.Cancelled, "skipped", stats.Skipped, "duration", r.now().Sub(start).Round(time.Millisecond)}
	if err != nil {
		r.log.Warn("source fetch partially failed", append(attrs, "err", err)...)
	} else {
		r.log.Info("source fetched", attrs...)
	}
}

// suppressLower cancels the messages of sources with lower priority that duplicate a message of
// source i. Sources are fetched independently, so those messages may have been published first.
func (r *Runner) suppressLower(i int) {
	if r.dedup == nil {
		return
	}
	for j := i + 1; j < len(r.sources); j++ {
		_, suppressed := r.dedup.Filter(r.activeMessages(r.sources[j:j+1]), r.activeMessages(r.sources[:j]))
		if len(suppressed) == 0 {
			continue
		}
		r.store.Cancel(slices.Collect(maps.Keys(suppressed)), r.now())
		r.mu.Lock()
		st := r.status[r.sources[j].Name()]
		st.Duplicates += len(suppressed)
		st.DuplicatesTotal += len(suppressed)
		r.mu.Unlock()
	}
}

// activeMessages returns the active (not cancelled) messages of the given sources.
func (r *Runner) activeMessages(sources []Source) []traff.Message {
	names := make(map[string]bool, len(sources))
	for _, s := range sources {
		names[s.Name()] = true
	}
	var res []traff.Message
	r.store.ForEach(func(e *store.Entry) {
		if names[e.Source] && !e.Cancelled() {
			res = append(res, e.Msg)
		}
	})
	return res
}

// Run fetches every source immediately and then periodically until ctx is cancelled: sources
// implementing IntervalSource at their own interval, all others at the runner's interval. Every
// source runs on its own, so that a slow or hanging one (the Autobahn API takes more than a minute
// per round) does not delay the others.
func (r *Runner) Run(ctx context.Context) {
	var wg sync.WaitGroup
	for i := range r.sources {
		wg.Go(func() { r.loop(ctx, r.intervalOf(i), i) })
	}
	wg.Wait()
}

// intervalOf returns the fetch interval of source i.
func (r *Runner) intervalOf(i int) time.Duration {
	if is, ok := r.sources[i].(IntervalSource); ok && is.Interval() > 0 {
		return is.Interval()
	}
	return r.interval
}

func (r *Runner) loop(ctx context.Context, interval time.Duration, i int) {
	t := time.NewTicker(interval)
	defer t.Stop()
	for {
		r.fetch(ctx, i)
		r.store.Purge(r.now())
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
	}
}

// staleAfter returns the time without a success after which source i counts as stale.
func (r *Runner) staleAfter(i int) time.Duration { return max(r.maxAge/2, 3*r.intervalOf(i)) }

// Status returns a copy of the status of all sources.
func (r *Runner) Status() []Status {
	r.mu.Lock()
	defer r.mu.Unlock()
	now := r.now()
	res := make([]Status, 0, len(r.sources))
	for i, s := range r.sources {
		st := *r.status[s.Name()]
		since := st.LastSuccess
		if since.IsZero() {
			since = r.started
		}
		st.Stale = !since.IsZero() && now.Sub(since) > r.staleAfter(i)
		st.Details = maps.Clone(st.Details)
		res = append(res, st)
	}
	return res
}
