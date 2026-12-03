// Package cache keeps answers for a short time and coalesces identical concurrent requests, so that many devices
// looking at the same station or train cause one request to DB.
package cache

import (
	"context"
	"sync"
	"time"
)

// Cache maps keys to values with a lifetime. Load runs one loader per key at a time; concurrent callers of the
// same key wait for it. Errors are not cached. It is safe for concurrent use.
type Cache[V any] struct {
	max     int
	timeout time.Duration
	now     func() time.Time

	mu    sync.Mutex
	items map[string]item[V]
	calls map[string]*call[V]
	hits  uint64
	miss  uint64
}

type item[V any] struct {
	value   V
	expires time.Time
}

type call[V any] struct {
	done  chan struct{}
	value V
	err   error
	ttl   time.Duration
}

// New returns a cache with at most max entries. A loader runs at most timeout (it is detached from the caller,
// whose cancellation must not abort the request other callers wait for). now may be nil (time.Now).
func New[V any](max int, timeout time.Duration, now func() time.Time) *Cache[V] {
	if now == nil {
		now = time.Now
	}
	if max < 1 {
		max = 1
	}
	return &Cache[V]{max: max, timeout: timeout, now: now, items: map[string]item[V]{}, calls: map[string]*call[V]{}}
}

// Get returns a cached value.
func (c *Cache[V]) Get(key string) (V, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	it, ok := c.items[key]
	if !ok || !c.now().Before(it.expires) {
		var zero V
		return zero, false
	}
	return it.value, true
}

// Put stores a value for ttl.
func (c *Cache[V]) Put(key string, value V, ttl time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.put(key, value, ttl)
}

func (c *Cache[V]) put(key string, value V, ttl time.Duration) {
	if ttl <= 0 {
		return
	}
	now := c.now()
	if _, exists := c.items[key]; !exists && len(c.items) >= c.max {
		for k, it := range c.items {
			if !now.Before(it.expires) {
				delete(c.items, k)
			}
		}
		// Still full: drop about a tenth (map order is random enough for a cache of short-lived entries).
		for k := range c.items {
			if len(c.items) < c.max-c.max/10 {
				break
			}
			delete(c.items, k)
		}
	}
	c.items[key] = item[V]{value: value, expires: now.Add(ttl)}
}

// Load returns the cached value of key, or runs load (once for all concurrent callers) and caches its value for
// the ttl it returns. hit reports whether the value came from the cache.
func (c *Cache[V]) Load(ctx context.Context, key string,
	load func(ctx context.Context) (V, time.Duration, error)) (value V, hit bool, err error) {
	c.mu.Lock()
	if it, ok := c.items[key]; ok && c.now().Before(it.expires) {
		c.hits++
		c.mu.Unlock()
		return it.value, true, nil
	}
	cl, running := c.calls[key]
	if !running {
		c.miss++
		cl = &call[V]{done: make(chan struct{})}
		c.calls[key] = cl
		go c.run(ctx, key, cl, load)
	}
	c.mu.Unlock()

	select {
	case <-cl.done:
		return cl.value, running, cl.err
	case <-ctx.Done():
		var zero V
		return zero, false, ctx.Err()
	}
}

func (c *Cache[V]) run(ctx context.Context, key string, cl *call[V], load func(context.Context) (V, time.Duration, error)) {
	lctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), c.timeout)
	defer cancel()
	cl.value, cl.ttl, cl.err = load(lctx)
	c.mu.Lock()
	delete(c.calls, key)
	if cl.err == nil {
		c.put(key, cl.value, cl.ttl)
	}
	c.mu.Unlock()
	close(cl.done)
}

// Stats returns the number of entries, hits and misses (loads started).
func (c *Cache[V]) Stats() (entries int, hits, misses uint64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	return len(c.items), c.hits, c.miss
}
