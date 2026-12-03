package cache

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type clock struct {
	mu sync.Mutex
	t  time.Time
}

func (c *clock) now() time.Time { c.mu.Lock(); defer c.mu.Unlock(); return c.t }
func (c *clock) add(d time.Duration) {
	c.mu.Lock()
	c.t = c.t.Add(d)
	c.mu.Unlock()
}

func TestLoadCachesUntilExpiry(t *testing.T) {
	clk := &clock{t: time.Unix(1000, 0)}
	c := New[string](10, time.Second, clk.now)
	var calls atomic.Int32
	load := func(context.Context) (string, time.Duration, error) {
		calls.Add(1)
		return fmt.Sprint("v", calls.Load()), 45 * time.Second, nil
	}
	v, hit, err := c.Load(context.Background(), "k", load)
	if v != "v1" || hit || err != nil {
		t.Fatalf("%v %v %v", v, hit, err)
	}
	v, hit, _ = c.Load(context.Background(), "k", load)
	if v != "v1" || !hit {
		t.Fatalf("second: %v %v", v, hit)
	}
	clk.add(45 * time.Second)
	v, hit, _ = c.Load(context.Background(), "k", load)
	if v != "v2" || hit {
		t.Fatalf("after expiry: %v %v", v, hit)
	}
	if n, hits, misses := c.Stats(); n != 1 || hits != 1 || misses != 2 {
		t.Errorf("stats %d %d %d", n, hits, misses)
	}
}

func TestLoadCoalesces(t *testing.T) {
	c := New[int](10, time.Second, nil)
	release := make(chan struct{})
	var calls atomic.Int32
	load := func(context.Context) (int, time.Duration, error) {
		calls.Add(1)
		<-release
		return 7, time.Minute, nil
	}
	var wg sync.WaitGroup
	results := make(chan int, 20)
	for i := 0; i < 20; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			v, _, err := c.Load(context.Background(), "k", load)
			if err == nil {
				results <- v
			}
		}()
	}
	// Wait until the loader runs, then release it.
	for calls.Load() == 0 {
		time.Sleep(time.Millisecond)
	}
	time.Sleep(20 * time.Millisecond)
	close(release)
	wg.Wait()
	close(results)
	n := 0
	for v := range results {
		if v != 7 {
			t.Errorf("value %d", v)
		}
		n++
	}
	if n != 20 || calls.Load() != 1 {
		t.Errorf("%d results, %d calls", n, calls.Load())
	}
}

func TestErrorsAreNotCached(t *testing.T) {
	c := New[int](10, time.Second, nil)
	boom := errors.New("boom")
	if _, _, err := c.Load(context.Background(), "k", func(context.Context) (int, time.Duration, error) {
		return 0, time.Minute, boom
	}); !errors.Is(err, boom) {
		t.Fatal(err)
	}
	v, hit, err := c.Load(context.Background(), "k", func(context.Context) (int, time.Duration, error) { return 3, time.Minute, nil })
	if v != 3 || hit || err != nil {
		t.Errorf("%v %v %v", v, hit, err)
	}
}

func TestCallerCancellationDoesNotAbortLoad(t *testing.T) {
	c := New[int](10, time.Second, nil)
	ctx, cancel := context.WithCancel(context.Background())
	started := make(chan struct{})
	release := make(chan struct{})
	go func() {
		<-started
		cancel()
	}()
	_, _, err := c.Load(ctx, "k", func(lctx context.Context) (int, time.Duration, error) {
		close(started)
		<-release
		return 5, time.Minute, lctx.Err()
	})
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("caller: %v", err)
	}
	close(release)
	// The detached load finishes and fills the cache.
	for i := 0; i < 100; i++ {
		if v, ok := c.Get("k"); ok {
			if v != 5 {
				t.Errorf("value %d", v)
			}
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Error("value not cached")
}

func TestLoaderTimeout(t *testing.T) {
	c := New[int](10, 20*time.Millisecond, nil)
	_, _, err := c.Load(context.Background(), "k", func(lctx context.Context) (int, time.Duration, error) {
		<-lctx.Done()
		return 0, 0, lctx.Err()
	})
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Errorf("%v", err)
	}
}

func TestEviction(t *testing.T) {
	clk := &clock{t: time.Unix(1000, 0)}
	c := New[int](10, time.Second, clk.now)
	for i := 0; i < 5; i++ {
		c.Put(fmt.Sprint("old", i), i, time.Second)
	}
	clk.add(2 * time.Second)
	for i := 0; i < 30; i++ {
		c.Put(fmt.Sprint("k", i), i, time.Minute)
		if n, _, _ := c.Stats(); n > 10 {
			t.Fatalf("%d entries", n)
		}
	}
	if _, ok := c.Get("k29"); !ok {
		t.Error("newest entry missing")
	}
	c.Put("zero", 1, 0)
	if _, ok := c.Get("zero"); ok {
		t.Error("ttl 0 cached")
	}
}
