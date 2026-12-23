package render

import (
	"context"
	"errors"
	"slices"
	"sync"
	"testing"
	"time"
)

// recorder starts blocking functions and records which ones ran.
type recorder struct {
	mu      sync.Mutex
	ran     []int
	started chan int
	release chan struct{}
}

func newRecorder() *recorder {
	return &recorder{started: make(chan int, 100), release: make(chan struct{})}
}

func (r *recorder) fn(key int) func() (int, error) {
	return func() (int, error) {
		r.mu.Lock()
		r.ran = append(r.ran, key)
		r.mu.Unlock()
		r.started <- key
		<-r.release
		return key * 10, nil
	}
}

func (r *recorder) expect(t *testing.T, want ...int) {
	t.Helper()
	var got []int
	for range want {
		select {
		case k := <-r.started:
			got = append(got, k)
		case <-time.After(2 * time.Second):
			t.Fatalf("started %v, want %v", got, want)
		}
	}
	slices.Sort(got)
	if !slices.Equal(got, want) {
		t.Fatalf("started %v, want %v", got, want)
	}
	select {
	case k := <-r.started:
		t.Fatalf("%d started as well", k)
	case <-time.After(30 * time.Millisecond):
	}
}

type result struct {
	val    int
	err    error
	shared bool
}

func start(q *Queue[int, int], ctx context.Context, key int, sources []string, fn func() (int, error)) chan result {
	ch := make(chan result, 1)
	entered := make(chan struct{})
	go func() {
		close(entered)
		v, err, shared := q.Do(ctx, key, sources, fn)
		ch <- result{v, err, shared}
	}()
	<-entered
	return ch
}

func (q *Queue[K, V]) waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	for deadline := time.Now().Add(2 * time.Second); ; time.Sleep(time.Millisecond) {
		q.mu.Lock()
		ok := cond()
		q.mu.Unlock()
		if ok {
			return
		}
		if time.Now().After(deadline) {
			t.Fatal("timeout: " + what)
		}
	}
}

func TestQueueLimitsPerSource(t *testing.T) {
	q := NewQueue[int, int](4, 2, time.Minute)
	r := newRecorder()
	var results []chan result
	// Source "a" hangs with many tiles; the tiles of "b" behind them still run.
	for k := 1; k <= 5; k++ {
		results = append(results, start(q, context.Background(), k, []string{"a"}, r.fn(k)))
		q.waitFor(t, "queued", func() bool { return len(q.jobs) == k })
	}
	results = append(results, start(q, context.Background(), 6, []string{"a", "b"}, r.fn(6)))
	q.waitFor(t, "queued", func() bool { return len(q.jobs) == 6 })
	for k := 7; k <= 9; k++ {
		results = append(results, start(q, context.Background(), k, []string{"b"}, r.fn(k)))
		q.waitFor(t, "queued", func() bool { return len(q.jobs) == k })
	}
	r.expect(t, 1, 2, 7, 8)
	close(r.release)
	for i, ch := range results {
		if res := <-ch; res.err != nil || res.val != (i+1)*10 || res.shared {
			t.Errorf("job %d: %+v", i+1, res)
		}
	}
	q.waitFor(t, "empty", func() bool { return q.running == 0 && len(q.jobs) == 0 && len(q.queued) == 0 && len(q.perSource) == 0 })
}

func TestQueueDropsAbandonedJobs(t *testing.T) {
	q := NewQueue[int, int](1, 1, time.Minute)
	r := newRecorder()
	runCtx, runCancel := context.WithCancel(context.Background())
	running := start(q, runCtx, 1, []string{"a"}, r.fn(1))
	r.expect(t, 1)
	ctx1, cancel1 := context.WithCancel(context.Background())
	ctx2, cancel2 := context.WithCancel(context.Background())
	w1 := start(q, ctx1, 2, []string{"a"}, r.fn(2))
	q.waitFor(t, "first waiter", func() bool { return q.jobs[2] != nil && q.jobs[2].waiters == 1 })
	w2 := start(q, ctx2, 2, []string{"a"}, r.fn(2))
	q.waitFor(t, "second waiter", func() bool { return q.jobs[2].waiters == 2 })
	w3 := start(q, context.Background(), 3, []string{"a"}, r.fn(3))
	q.waitFor(t, "third job", func() bool { return q.jobs[3] != nil })

	cancel1()
	if res := <-w1; !errors.Is(res.err, context.Canceled) {
		t.Errorf("%+v", res)
	}
	q.waitFor(t, "still queued for the second waiter", func() bool { return q.jobs[2] != nil })
	cancel2()
	if res := <-w2; !errors.Is(res.err, context.Canceled) {
		t.Errorf("%+v", res)
	}
	q.waitFor(t, "dropped", func() bool { return q.jobs[2] == nil && len(q.queued) == 1 })

	// The running one finishes although nobody waits: its result is worth caching.
	runCancel()
	if res := <-running; !errors.Is(res.err, context.Canceled) {
		t.Errorf("%+v", res)
	}
	close(r.release)
	if res := <-w3; res.val != 30 || res.err != nil {
		t.Errorf("%+v", res)
	}
	if !slices.Equal(r.ran, []int{1, 3}) {
		t.Errorf("ran %v", r.ran)
	}
}

func TestQueueTimeoutAndSharing(t *testing.T) {
	q := NewQueue[int, int](1, 1, 30*time.Millisecond)
	r := newRecorder()
	first := start(q, context.Background(), 1, []string{"a"}, r.fn(1))
	r.expect(t, 1)
	second := start(q, context.Background(), 1, []string{"a"}, r.fn(1))
	if _, err, _ := q.Do(context.Background(), 2, []string{"b"}, r.fn(2)); !errors.Is(err, ErrOverloaded) {
		t.Errorf("err = %v", err)
	}
	close(r.release)
	for _, ch := range []chan result{first, second} {
		if res := <-ch; res.val != 10 || res.err != nil || !res.shared {
			t.Errorf("%+v", res)
		}
	}
	// Panics become errors and free the slot.
	if _, err, _ := q.Do(context.Background(), 3, nil, func() (int, error) { panic("boom") }); err == nil {
		t.Error("panic not reported")
	}
	if v, err, shared := q.Do(context.Background(), 3, nil, func() (int, error) { return 7, nil }); v != 7 || err != nil || shared {
		t.Error(v, err, shared)
	}
}

func TestBreaker(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	b := NewBreaker(3, time.Minute, func() time.Time { return now })
	he, nw := []string{"he"}, []string{"nw"}
	b.Failure(he)
	b.Failure(he)
	b.Success([]string{"he", "nw"}) // resets the count
	b.Failure(he)
	b.Failure(he)
	b.Failure([]string{"he", "nw"}) // unknown which one
	if !b.Allow(he) {
		t.Fatal("paused after 2 failures in a row")
	}
	if p := b.Failure(he); p != "he" {
		t.Fatalf("paused %q", p)
	}
	if b.Failure(he) != "" { // a late one
		t.Error("paused twice")
	}
	if b.Allow(he) || b.Allow([]string{"nw", "he"}) || !b.Allow(nw) {
		t.Error("wrong sources paused")
	}
	now = now.Add(time.Minute)
	if !b.Allow(he) {
		t.Error("no test request after the pause")
	}
	if b.Allow(he) {
		t.Error("second request before the test finished")
	}
	b.Failure(he)
	if b.Allow(he) {
		t.Error("allowed after a failed test")
	}
	now = now.Add(time.Minute)
	if !b.Allow(he) {
		t.Error("no second test")
	}
	b.Success(he)
	if !b.Allow(he) || !b.Allow(he) {
		t.Error("still paused after a success")
	}
}
