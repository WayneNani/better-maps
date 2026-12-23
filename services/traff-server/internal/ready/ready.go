// Package ready serves /readyz for the monitoring: whether the service can do its job, i.e. whether its backend works
// (/healthz only says that the process answers). The answer is 200 "ok" or 503 with one word, without a token and
// without details. The result is kept for a while and only one check runs at a time, so that nobody can load the
// backend through this endpoint.
package ready

import (
	"context"
	"io"
	"net/http"
	"sync"
	"time"
)

const (
	// TTL is how long a result is kept.
	TTL = 30 * time.Second
	// Timeout of one check.
	Timeout = 5 * time.Second
)

// Check returns "" if the service is ready, otherwise one word that says what is missing.
type Check func(ctx context.Context) string

// Probe is the handler of /readyz.
type Probe struct {
	check Check
	now   func() time.Time

	mu      sync.Mutex
	last    string
	at      time.Time     // zero before the first result
	running chan struct{} // closed when the running check ends, nil if none runs
}

// New returns the handler. now may be nil (time.Now).
func New(check Check, now func() time.Time) *Probe {
	if now == nil {
		now = time.Now
	}
	return &Probe{check: check, now: now}
}

// state returns the last result, after a new check if it is too old. Concurrent requests share the check.
func (p *Probe) state(ctx context.Context) (string, bool) {
	p.mu.Lock()
	fresh := !p.at.IsZero() && p.now().Sub(p.at) < TTL
	if !fresh && p.running == nil {
		p.running = make(chan struct{})
		go p.run(p.running)
	}
	running, last, known := p.running, p.last, !p.at.IsZero()
	p.mu.Unlock()
	if fresh {
		return last, true
	}
	select {
	case <-running:
		p.mu.Lock()
		defer p.mu.Unlock()
		return p.last, true
	case <-ctx.Done():
		return last, known
	}
}

func (p *Probe) run(done chan struct{}) {
	ctx, cancel := context.WithTimeout(context.Background(), Timeout)
	defer cancel()
	res := p.check(ctx)
	p.mu.Lock()
	defer p.mu.Unlock()
	p.last, p.at, p.running = res, p.now(), nil
	close(done)
}

func (p *Probe) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.Header().Set("Allow", "GET, HEAD")
		w.WriteHeader(http.StatusMethodNotAllowed)
		return
	}
	word, known := p.state(r.Context())
	if !known {
		return // the client has gone
	}
	if word != "" {
		w.WriteHeader(http.StatusServiceUnavailable)
		io.WriteString(w, word+"\n")
		return
	}
	io.WriteString(w, "ok\n")
}
