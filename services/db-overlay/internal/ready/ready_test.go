package ready

import (
	"context"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func get(p *Probe, method string) (int, string) {
	w := httptest.NewRecorder()
	p.ServeHTTP(w, httptest.NewRequest(method, "/readyz", nil))
	return w.Code, w.Body.String()
}

func TestProbe(t *testing.T) {
	var mu sync.Mutex
	now := time.Unix(1_800_000_000, 0)
	clock := func() time.Time { mu.Lock(); defer mu.Unlock(); return now }
	advance := func(d time.Duration) { mu.Lock(); now = now.Add(d); mu.Unlock() }
	word := "backend"
	calls := 0
	p := New(func(ctx context.Context) string {
		if _, ok := ctx.Deadline(); !ok {
			t.Error("check without a time limit")
		}
		calls++
		return word
	}, clock)
	if code, body := get(p, "GET"); code != 503 || body != "backend\n" {
		t.Fatal(code, body)
	}
	word = ""
	advance(TTL - time.Second)
	if code, _ := get(p, "GET"); code != 503 || calls != 1 {
		t.Errorf("result not kept: %d, %d checks", code, calls)
	}
	advance(time.Second)
	for range 100 {
		if code, body := get(p, "GET"); code != 200 || body != "ok\n" {
			t.Fatal(code, body)
		}
	}
	if calls != 2 {
		t.Errorf("%d checks", calls)
	}
	if code, _ := get(p, "POST"); code != 405 {
		t.Error(code)
	}
}

// Many requests at once cause one check.
func TestProbeSharesTheCheck(t *testing.T) {
	var calls atomic.Int32
	release := make(chan struct{})
	p := New(func(context.Context) string { calls.Add(1); <-release; return "" }, nil)
	var wg sync.WaitGroup
	for range 50 {
		wg.Go(func() {
			if code, _ := get(p, "GET"); code != 200 {
				t.Error(code)
			}
		})
	}
	// A client that gives up does not wait for the check.
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	p.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "/readyz", nil).WithContext(ctx))
	time.Sleep(20 * time.Millisecond)
	close(release)
	wg.Wait()
	if calls.Load() != 1 {
		t.Errorf("%d checks", calls.Load())
	}
}
