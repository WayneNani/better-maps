// Package render schedules the tile renderings: it merges concurrent requests for the same tile, limits how many run
// at the same time, in total and per imagery source, and drops queued tiles nobody waits for any more.
package render

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"time"
)

// ErrOverloaded means the rendering did not get a slot in time.
var ErrOverloaded = errors.New("overloaded")

// Queue runs one function per key at a time. It is safe for concurrent use.
type Queue[K comparable, V any] struct {
	max, maxPerSource int
	timeout           time.Duration

	mu        sync.Mutex
	jobs      map[K]*job[K, V] // queued and running
	queued    []*job[K, V]     // in the order of arrival
	running   int
	perSource map[string]int
}

type job[K comparable, V any] struct {
	key     K
	sources []string
	run     func() (V, error)
	timer   *time.Timer
	waiters int
	shared  bool
	started bool

	done chan struct{}
	val  V
	err  error
}

// NewQueue returns a queue that runs at most max functions at a time, at most maxPerSource of them for the same
// source. A function that does not get a slot within timeout fails with ErrOverloaded.
func NewQueue[K comparable, V any](max, maxPerSource int, timeout time.Duration) *Queue[K, V] {
	return &Queue[K, V]{max: max, maxPerSource: maxPerSource, timeout: timeout, jobs: map[K]*job[K, V]{}, perSource: map[string]int{}}
}

// Do runs fn, which uses the given sources, once for all concurrent callers with the same key. shared reports whether
// the result was shared. If ctx ends first, Do returns its error; when the last caller has gone, a queued fn is
// dropped, a running one finishes.
func (q *Queue[K, V]) Do(ctx context.Context, key K, sources []string, fn func() (V, error)) (v V, err error, shared bool) {
	q.mu.Lock()
	j, ok := q.jobs[key]
	if ok {
		j.shared = true
	} else {
		j = &job[K, V]{key: key, sources: sources, run: fn, done: make(chan struct{})}
		q.jobs[key] = j
		q.queued = append(q.queued, j)
		q.dispatch()
		if !j.started {
			j.timer = time.AfterFunc(q.timeout, func() { q.drop(j, ErrOverloaded) })
		}
	}
	j.waiters++
	q.mu.Unlock()

	select {
	case <-j.done:
		return j.val, j.err, j.shared
	case <-ctx.Done():
		q.mu.Lock()
		j.waiters--
		gone := j.waiters == 0
		q.mu.Unlock()
		if gone {
			q.drop(j, ctx.Err())
		}
		return v, ctx.Err(), false
	}
}

// drop removes a job that has not started yet.
func (q *Queue[K, V]) drop(j *job[K, V], err error) {
	q.mu.Lock()
	defer q.mu.Unlock()
	if j.started || (j.waiters > 0 && !errors.Is(err, ErrOverloaded)) {
		return
	}
	for i, o := range q.queued {
		if o == j {
			q.queued = append(q.queued[:i], q.queued[i+1:]...)
			delete(q.jobs, j.key)
			if j.timer != nil {
				j.timer.Stop()
			}
			j.err = err
			close(j.done)
			return
		}
	}
}

// dispatch starts the queued jobs for which there are slots, the oldest first. A job whose source has no slot does
// not hold up those behind it: one hanging server must not stop the others. Callers hold q.mu.
func (q *Queue[K, V]) dispatch() {
	rest := q.queued[:0]
	for _, j := range q.queued {
		if q.running >= q.max || !q.sourcesFree(j) {
			rest = append(rest, j)
			continue
		}
		j.started = true
		if j.timer != nil {
			j.timer.Stop()
		}
		q.running++
		for _, s := range j.sources {
			q.perSource[s]++
		}
		go q.execute(j)
	}
	clear(q.queued[len(rest):])
	q.queued = rest
}

func (q *Queue[K, V]) sourcesFree(j *job[K, V]) bool {
	for _, s := range j.sources {
		if q.perSource[s] >= q.maxPerSource {
			return false
		}
	}
	return true
}

func (q *Queue[K, V]) execute(j *job[K, V]) {
	func() {
		defer func() {
			if r := recover(); r != nil {
				j.err = fmt.Errorf("panic: %v", r)
			}
		}()
		j.val, j.err = j.run()
	}()
	q.mu.Lock()
	defer q.mu.Unlock()
	delete(q.jobs, j.key)
	q.running--
	for _, s := range j.sources {
		if q.perSource[s]--; q.perSource[s] == 0 {
			delete(q.perSource, s)
		}
	}
	close(j.done)
	q.dispatch()
}
