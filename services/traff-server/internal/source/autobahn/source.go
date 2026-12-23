package autobahn

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"maps"
	"net/http"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/WayneNani/better-maps/services/traff-server/internal/source"
	"github.com/WayneNani/better-maps/services/traff-server/internal/traff"
)

// Germany, slightly padded. Used as coverage area of the source.
var germany = traff.BBox{MinLat: 47.2, MinLon: 5.8, MaxLat: 55.1, MaxLon: 15.1}

// Limits of a fetch.
const (
	// DefaultMaxAge is the age after which the items of a failing road/service are dropped.
	DefaultMaxAge = time.Hour
	// DefaultParallel is the number of requests under way at the same time. The starts are still
	// spaced by Client.MinInterval, so the API sees no more requests per second.
	DefaultParallel = 3
	// maxConsecutiveFailures ends a round: the API is down, asking for the other roads is useless.
	maxConsecutiveFailures = 5
	// roundTimeout ends a round that takes far too long (normally 1.5 to 2 minutes).
	roundTimeout = 10 * time.Minute
)

var errRoundStopped = errors.New("round stopped, the API does not answer")

// fetched are the items of a road/service and the time they were fetched.
type fetched struct {
	items []Item
	at    time.Time
}

// Source fetches roadworks, warnings and closures for all (or selected) motorways.
type Source struct {
	client   *Client
	roads    []string // fixed road list; empty = ask the API
	services []string
	tz       *time.Location
	log      *slog.Logger
	maxAge   time.Duration
	parallel int

	mu        sync.Mutex
	lastRoads []string
	last      map[string]fetched // "road|service" -> last successful fetch
	details   map[string]int
}

// NewSource creates a source. roads may be empty to fetch all roads listed by the API.
func NewSource(client *Client, roads []string, tz *time.Location, log *slog.Logger) *Source {
	return &Source{client: client, roads: roads, services: DefaultServices, tz: tz, log: log,
		maxAge: DefaultMaxAge, parallel: DefaultParallel, last: map[string]fetched{}}
}

// SetMaxAge sets the age after which the items of a failing road/service are dropped. It must be
// called before the first Fetch.
func (s *Source) SetMaxAge(d time.Duration) { s.maxAge = d }

// SetParallel sets the number of requests under way at the same time. It must be called before
// the first Fetch.
func (s *Source) SetParallel(n int) { s.parallel = max(1, n) }

// Name implements source.Source.
func (s *Source) Name() string { return "autobahn" }

// Coverage implements source.Source.
func (s *Source) Coverage() []traff.BBox { return []traff.BBox{germany} }

// Details implements source.DetailsReporter: road/service requests of the last round, how many of
// them failed, how many of those were answered with older items (reused) or with nothing because
// there are none younger than the maximum age (missing), and the age of the oldest reused items.
func (s *Source) Details() map[string]int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return maps.Clone(s.details)
}

// job is one road/service request, outcome its result.
type job struct{ road, svc string }

func (j job) key() string { return j.road + "|" + j.svc }

type outcome struct {
	items []Item
	err   error
}

// outage reports whether err tells that the API is not working, as opposed to an answer that is
// just not usable for one road (e.g. 404).
func outage(err error) bool {
	var he *HTTPError
	if errors.As(err, &he) {
		return he.Status >= 500 || he.Status == http.StatusTooManyRequests
	}
	return true
}

// request asks the API for all jobs, a few at a time. After maxConsecutiveFailures failures in a
// row or after roundTimeout the rest fails without a request.
func (s *Source) request(ctx context.Context, jobs []job) []outcome {
	ctx, cancel := context.WithTimeout(ctx, roundTimeout)
	defer cancel()
	res := make([]outcome, len(jobs))
	var mu sync.Mutex
	next, consecutive, stopped := 0, 0, false
	take := func() (int, bool) {
		mu.Lock()
		defer mu.Unlock()
		if ctx.Err() != nil || next >= len(jobs) {
			return 0, false
		}
		next++
		return next - 1, true
	}
	var wg sync.WaitGroup
	for range min(s.parallel, len(jobs)) {
		wg.Go(func() {
			for {
				i, ok := take()
				if !ok {
					return
				}
				items, err := s.client.Items(ctx, jobs[i].road, jobs[i].svc)
				mu.Lock()
				switch {
				case err == nil:
					consecutive = 0
				case stopped:
					err = errRoundStopped // interrupted by the stop below
				case outage(err):
					if consecutive++; consecutive >= maxConsecutiveFailures {
						stopped = true
						cancel()
					}
				}
				res[i] = outcome{items: items, err: err}
				mu.Unlock()
			}
		})
	}
	wg.Wait()
	for i := next; i < len(jobs); i++ {
		res[i].err = errRoundStopped
	}
	return res
}

// Fetch implements source.Source. Failures of single road/service requests do not abort the
// fetch: the items of the last successful request for that road/service are used instead, as long
// as they are not older than the maximum age, and a source.PartialError is returned together with
// the messages.
func (s *Source) Fetch(ctx context.Context, now time.Time) ([]traff.Message, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	roads := s.roads
	var errs []error
	if len(roads) == 0 {
		r, err := s.client.Roads(ctx)
		switch {
		case err == nil:
			s.lastRoads = r
			roads = r
		case len(s.lastRoads) > 0:
			errs = append(errs, err)
			roads = s.lastRoads
		default:
			return nil, err
		}
	}
	jobs := make([]job, 0, len(roads)*len(s.services))
	keep := map[string]bool{}
	for _, road := range roads {
		for _, svc := range s.services {
			if j := (job{road, svc}); !keep[j.key()] {
				keep[j.key()] = true
				jobs = append(jobs, j)
			}
		}
	}
	results := s.request(ctx, jobs)
	if ctx.Err() != nil {
		return nil, ctx.Err()
	}

	failed, reused, missing, stopped := 0, 0, 0, false
	oldest := time.Duration(0)
	var msgs []traff.Message
	seen := map[string]bool{}
	skipped := map[string]int{}
	for i, j := range jobs {
		items, err := results[i].items, results[i].err
		if err == nil {
			s.last[j.key()] = fetched{items: items, at: now}
		} else {
			failed++
			if errors.Is(err, errRoundStopped) {
				stopped = true
			} else if len(errs) < 5 {
				errs = append(errs, err)
			}
			last, ok := s.last[j.key()]
			if age := now.Sub(last.at); ok && age <= s.maxAge {
				reused++
				oldest = max(oldest, age)
				items = last.items
			} else {
				missing++
				delete(s.last, j.key())
			}
		}
		for i := range items {
			m, err := MapItem(j.road, j.svc, &items[i], now, s.tz)
			if err != nil {
				skipped[err.Error()]++
				continue
			}
			if seen[m.ID] {
				continue
			}
			seen[m.ID] = true
			msgs = append(msgs, m)
		}
	}
	for key := range s.last {
		if !keep[key] {
			delete(s.last, key)
		}
	}
	s.details = map[string]int{"requests": len(jobs), "failed": failed, "reused": reused, "missing": missing,
		"oldest_reused_seconds": int(oldest / time.Second)}
	if len(skipped) > 0 && s.log != nil {
		attrs := make([]any, 0, 2*len(skipped))
		reasons := make([]string, 0, len(skipped))
		for r := range skipped {
			reasons = append(reasons, r)
		}
		sort.Strings(reasons)
		for _, r := range reasons {
			attrs = append(attrs, strings.ReplaceAll(r, " ", "_"), skipped[r])
		}
		s.log.Debug("autobahn items skipped", attrs...)
	}
	if msgs == nil {
		msgs = []traff.Message{}
	}
	if stopped {
		errs = append(errs, errRoundStopped)
	}
	if failed > 0 || len(errs) > 0 {
		return msgs, &source.PartialError{Failed: failed, Total: len(jobs),
			Err: fmt.Errorf("autobahn: %d of %d requests failed: %w", failed, len(jobs), errors.Join(errs...))}
	}
	return msgs, nil
}
