package render

import (
	"sync"
	"time"
)

// Breaker remembers which imagery sources are down, so that their tiles fail at once instead of occupying slots until
// the timeout. After Threshold failures in a row a source is skipped for Pause; then one request tries it again.
type Breaker struct {
	threshold int
	pause     time.Duration
	now       func() time.Time

	mu    sync.Mutex
	state map[string]*sourceState
}

type sourceState struct {
	failures int
	until    time.Time
}

// NewBreaker returns a breaker. now may be nil (time.Now).
func NewBreaker(threshold int, pause time.Duration, now func() time.Time) *Breaker {
	if now == nil {
		now = time.Now
	}
	return &Breaker{threshold: threshold, pause: pause, now: now, state: map[string]*sourceState{}}
}

// Allow reports whether all sources may be asked.
func (b *Breaker) Allow(sources []string) bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	now := b.now()
	for _, s := range sources {
		if st := b.state[s]; st != nil && now.Before(st.until) {
			return false
		}
	}
	for _, s := range sources {
		if st := b.state[s]; st != nil && !st.until.IsZero() {
			// The pause is over: this request is the test, the others wait for its result (or the next pause).
			st.until = now.Add(b.pause)
		}
	}
	return true
}

// Success records that all sources answered.
func (b *Breaker) Success(sources []string) {
	b.mu.Lock()
	defer b.mu.Unlock()
	for _, s := range sources {
		delete(b.state, s)
	}
}

// Failure records a failed rendering and returns the source that is skipped from now on, if any. With several sources
// it is unknown which one failed, so nothing is recorded: tiles with a single source tell soon enough.
func (b *Breaker) Failure(sources []string) (paused string) {
	if len(sources) != 1 {
		return ""
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	st := b.state[sources[0]]
	if st == nil {
		st = &sourceState{}
		b.state[sources[0]] = st
	}
	st.failures++
	if st.failures < b.threshold || b.now().Before(st.until) {
		return ""
	}
	st.until = b.now().Add(b.pause)
	return sources[0]
}
