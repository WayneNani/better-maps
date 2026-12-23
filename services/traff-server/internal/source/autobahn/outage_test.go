package autobahn

import (
	"context"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// An outage of the API must not keep the last items alive forever.
func TestOutageDropsOldItems(t *testing.T) {
	api, srv := newFakeAPI(t)
	src := NewSource(NewClient(srv.URL, "", 0), []string{"A7", "A9"}, berlin(t), discardLogger())
	msgs, err := src.Fetch(context.Background(), fixtureNow)
	if err != nil || len(msgs) != 3+42+58+17 {
		t.Fatalf("first fetch: %d messages, %v", len(msgs), err)
	}
	fail := func(road string, status int) {
		api.mu.Lock()
		defer api.mu.Unlock()
		for _, svc := range DefaultServices {
			api.fail["/"+road+"/services/"+svc] = status
		}
	}
	fail("A9", http.StatusServiceUnavailable)
	msgs, err = src.Fetch(context.Background(), fixtureNow.Add(55*time.Minute))
	if err == nil || len(msgs) < 3+42+17 { // short-lived items may end in the meantime
		t.Errorf("after 55 minutes: %d messages, %v", len(msgs), err)
	}
	// After an hour the items of the failing road are gone; the other road is fresh.
	msgs, err = src.Fetch(context.Background(), fixtureNow.Add(65*time.Minute))
	if err == nil || len(msgs) == 0 {
		t.Fatalf("after 65 minutes: %d messages, %v", len(msgs), err)
	}
	for _, m := range msgs {
		if m.Location.RoadRef == "A 9" {
			t.Fatalf("message %s of the failing road is still reported", m.ID)
		}
	}
	// The whole API is down.
	fail("A7", http.StatusServiceUnavailable)
	msgs, err = src.Fetch(context.Background(), fixtureNow.Add(130*time.Minute))
	if err == nil || msgs == nil || len(msgs) != 0 {
		t.Errorf("API down for more than an hour: %d messages (nil: %v), %v", len(msgs), msgs == nil, err)
	}
	// It comes back.
	fail("A7", 0)
	fail("A9", 0)
	if msgs, err = src.Fetch(context.Background(), fixtureNow); err != nil || len(msgs) != 120 {
		t.Errorf("after the outage: %d messages, %v", len(msgs), err)
	}
}

// A dead API is not asked for every road.
func TestOutageStopsTheRound(t *testing.T) {
	var requests atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		http.Error(w, "down", http.StatusBadGateway)
	}))
	defer srv.Close()
	roads := make([]string, 100)
	for i := range roads {
		roads[i] = "A" + string(rune('0'+i/10)) + string(rune('0'+i%10))
	}
	src := NewSource(NewClient(srv.URL, "", 0), roads, berlin(t), discardLogger())
	msgs, err := src.Fetch(context.Background(), fixtureNow)
	if err == nil || len(msgs) != 0 {
		t.Errorf("%d messages, %v", len(msgs), err)
	}
	if n := requests.Load(); n > 12 {
		t.Errorf("%d requests to a dead API", n)
	}
}

// Answers that are only unusable for one road (404) do not stop the round.
func TestNotFoundDoesNotStopTheRound(t *testing.T) {
	var requests atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		http.NotFound(w, r)
	}))
	defer srv.Close()
	src := NewSource(NewClient(srv.URL, "", 0), []string{"A1", "A2", "A3", "A4", "A5", "A6"}, berlin(t), discardLogger())
	if _, err := src.Fetch(context.Background(), fixtureNow); err == nil {
		t.Error("no error")
	}
	if n := requests.Load(); n != 18 {
		t.Errorf("%d requests, want 18", n)
	}
	if d := src.Details(); d["requests"] != 18 || d["failed"] != 18 || d["missing"] != 18 || d["reused"] != 0 {
		t.Errorf("details %v", d)
	}
}

// A few requests run in parallel, but their starts stay spaced.
func TestParallelRequestsStaySpaced(t *testing.T) {
	var mu sync.Mutex
	var starts []time.Time
	inside, peak := 0, 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		starts = append(starts, time.Now())
		inside++
		peak = max(peak, inside)
		mu.Unlock()
		time.Sleep(100 * time.Millisecond)
		mu.Lock()
		inside--
		mu.Unlock()
		w.Write([]byte(`{}`))
	}))
	defer srv.Close()
	src := NewSource(NewClient(srv.URL, "", 30*time.Millisecond), []string{"A1", "A2", "A3", "A4"}, berlin(t), discardLogger())
	src.SetParallel(3)
	if _, err := src.Fetch(context.Background(), fixtureNow); err != nil {
		t.Fatal(err)
	}
	if peak != 3 || len(starts) != 12 {
		t.Errorf("peak %d, %d requests", peak, len(starts))
	}
	if d := starts[len(starts)-1].Sub(starts[0]); d < 11*30*time.Millisecond-20*time.Millisecond {
		t.Errorf("12 requests started within %v", d)
	}
}
