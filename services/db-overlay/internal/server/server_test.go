package server

import (
	"bytes"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/WayneNani/better-maps/services/db-overlay/internal/auth"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/guard"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/overlay"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/vendo"
)

const token = "test-token-0123456789abcdefghij"

// upstream serves the fixtures of the vendo package by endpoint.
type upstream struct {
	mu      sync.Mutex
	status  int
	count   int
	lastReq string
}

func (u *upstream) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(r.Body)
	u.mu.Lock()
	u.count++
	u.lastReq = r.URL.Path + " " + string(body)
	status := u.status
	u.mu.Unlock()
	if status != 0 {
		w.WriteHeader(status)
		w.Write([]byte(`{"status":"ERROR","code":"OPS_BLOCKED"}`))
		return
	}
	file := ""
	switch {
	case strings.HasSuffix(r.URL.Path, "/bahnhofstafel/abfahrt"):
		file = "board_siegburg_ice523.json"
		if bytes.Contains(body, []byte("8000207")) {
			file = "board_koeln.json"
		}
	case strings.Contains(r.URL.Path, "/zuglauf/"):
		file = "zuglauf_ice523.json"
	case strings.HasSuffix(r.URL.Path, "/location/nearby"):
		file = "nearby_siegburg.json"
	case strings.HasSuffix(r.URL.Path, "/location/search"):
		file = "search_siegburg.json"
	}
	b, _ := os.ReadFile("../vendo/testdata/" + file)
	w.Header().Set("Content-Type", "application/json")
	w.Write(b)
}

type env struct {
	srv  *httptest.Server
	up   *upstream
	logs *bytes.Buffer
}

func newEnv(t *testing.T, now time.Time) *env {
	t.Helper()
	up := &upstream{}
	db := httptest.NewServer(up)
	t.Cleanup(db.Close)
	client, err := vendo.New(vendo.Config{BaseURL: db.URL, UserAgent: "test"})
	if err != nil {
		t.Fatal(err)
	}
	clock := func() time.Time { return now }
	svc := overlay.New(client, guard.New(guard.DefaultConfig(), clock), overlay.DefaultConfig(), clock)
	tokens, err := auth.Parse(strings.NewReader(auth.HashLine("pixel", token) + "\n"))
	if err != nil {
		t.Fatal(err)
	}
	logs := &bytes.Buffer{}
	logger := slog.New(slog.NewTextHandler(logs, nil))
	srv := httptest.NewServer(New(DefaultConfig(), tokens, svc, logger, clock).Handler())
	t.Cleanup(srv.Close)
	return &env{srv: srv, up: up, logs: logs}
}

func (e *env) get(t *testing.T, path string, withToken bool) (*http.Response, map[string]any) {
	t.Helper()
	req, _ := http.NewRequest("GET", e.srv.URL+path, nil)
	if withToken {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	var body map[string]any
	b, _ := io.ReadAll(res.Body)
	_ = json.Unmarshal(b, &body)
	return res, body
}

func berlin(s string) time.Time {
	t, _ := time.ParseInLocation("2006-01-02 15:04", s, vendo.Berlin)
	return t
}

func TestHealthAndAuth(t *testing.T) {
	e := newEnv(t, berlin("2026-11-26 05:00"))
	res, _ := e.get(t, "/healthz", false)
	if res.StatusCode != 200 {
		t.Errorf("healthz %d", res.StatusCode)
	}
	res, body := e.get(t, "/v1/departures?eva=8005556", false)
	if res.StatusCode != 401 || body["error"] != "unauthorized" || res.Header.Get("WWW-Authenticate") == "" {
		t.Errorf("no token: %d %v", res.StatusCode, body)
	}
	req, _ := http.NewRequest("GET", e.srv.URL+"/v1/departures?eva=8005556", nil)
	req.Header.Set("Authorization", "Bearer wrong-token-0123456789abcdef")
	if res, _ := http.DefaultClient.Do(req); res.StatusCode != 401 {
		t.Errorf("wrong token: %d", res.StatusCode)
	}
	req, _ = http.NewRequest("POST", e.srv.URL+"/v1/trip", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	if res, _ := http.DefaultClient.Do(req); res.StatusCode != 405 {
		t.Errorf("POST: %d", res.StatusCode)
	}
	if res, _ := e.get(t, "/v1/unknown", true); res.StatusCode != 404 {
		t.Errorf("unknown path: %d", res.StatusCode)
	}
	if e.up.count != 0 {
		t.Errorf("%d upstream requests", e.up.count)
	}
}

func TestTripICE523(t *testing.T) {
	e := newEnv(t, berlin("2026-11-26 05:00"))
	q := url.Values{"train": {"ICE 523"}, "date": {"2026-11-26"}, "time": {"2026-11-26T05:45:00+01:00"},
		"name": {"Siegburg/Bonn"}, "lat": {"50.7936"}, "lon": {"7.2034"}}
	res, body := e.get(t, "/v1/trip?"+q.Encode(), true)
	if res.StatusCode != 200 {
		t.Fatalf("status %d %v", res.StatusCode, body)
	}
	if res.Header.Get("Cache-Control") != "private, max-age=30" {
		t.Errorf("cache control %q", res.Header.Get("Cache-Control"))
	}
	trip := body["trip"].(map[string]any)
	if trip["line"] != "ICE 523" || body["stationStop"].(float64) != 3 || body["source"] != Source {
		t.Fatalf("body %v", body)
	}
	stop := trip["stops"].([]any)[3].(map[string]any)
	if stop["plannedDeparture"] != "2026-11-26T06:00:00+01:00" || stop["departure"] != "2026-11-26T06:02:00+01:00" ||
		stop["plannedPlatform"] != "1" || stop["platform"] != "2" {
		t.Errorf("stop %v", stop)
	}
	if st := trip["stops"].([]any)[3].(map[string]any)["station"].(map[string]any); st["eva"] != "8005556" || st["lat"] == nil {
		t.Errorf("station %v", st)
	}
	if !trip["stops"].([]any)[2].(map[string]any)["cancelled"].(bool) {
		t.Error("cancelled stop not marked")
	}

	// The log knows the device, never the station, the train or the token.
	logs := e.logs.String()
	for _, secret := range []string{"Siegburg", "523", token, "8005556", "127.0.0.1"} {
		if strings.Contains(logs, secret) {
			t.Errorf("log contains %q: %s", secret, logs)
		}
	}
	if !strings.Contains(logs, "device=pixel") || !strings.Contains(logs, "path=trip") {
		t.Errorf("log %s", logs)
	}
}

func TestTripByID(t *testing.T) {
	e := newEnv(t, berlin("2026-11-26 05:00"))
	res, body := e.get(t, "/v1/trip?id="+url.QueryEscape("2|#VN#1#DA#261126#ZE#523#"), true)
	if res.StatusCode != 200 || body["trip"].(map[string]any)["number"] != "523" {
		t.Errorf("%d %v", res.StatusCode, body)
	}
	if res, _ := e.get(t, "/v1/trip?id=nonsense", true); res.StatusCode != 400 {
		t.Errorf("invalid id: %d", res.StatusCode)
	}
}

func TestBadRequests(t *testing.T) {
	e := newEnv(t, berlin("2026-11-26 05:00"))
	for _, path := range []string{
		"/v1/departures",
		"/v1/departures?eva=abc",
		"/v1/departures?eva=8005556&lat=x&lon=1",
		"/v1/departures?eva=8005556&when=tomorrow",
		"/v1/departures?eva=8005556&duration=600",
		"/v1/departures?eva=8005556&duration=x",
		"/v1/trip?eva=8005556&time=2026-11-26T05:45:00%2B01:00",
		"/v1/trip?eva=8005556&number=523",
		"/v1/trip?eva=8005556&number=523&date=26.11.2026&time=2026-11-26T05:45:00%2B01:00",
		"/v1/trip?eva=8005556&train=" + strings.Repeat("x", 41),
		"/v1/station?lat=1&lon=1",
	} {
		res, body := e.get(t, path, true)
		if res.StatusCode != 400 || body["error"] != "bad_request" || body["message"] == "" {
			t.Errorf("%s: %d %v", path, res.StatusCode, body)
		}
	}
	if e.up.count != 0 {
		t.Errorf("%d upstream requests for bad requests", e.up.count)
	}
}

func TestNotFound(t *testing.T) {
	e := newEnv(t, berlin("2026-11-26 05:00"))
	res, body := e.get(t, "/v1/trip?eva=8005556&number=999&time=2026-11-26T05:45:00%2B01:00", true)
	if res.StatusCode != 404 || body["error"] != "not_found" {
		t.Errorf("%d %v", res.StatusCode, body)
	}
}

func TestDeparturesAndStation(t *testing.T) {
	e := newEnv(t, berlin("2026-11-26 05:00"))
	res, body := e.get(t, "/v1/departures?name=Siegburg%2FBonn&lat=50.7936&lon=7.2034&when=2026-11-26T05:30:00%2B01:00&duration=60", true)
	if res.StatusCode != 200 {
		t.Fatalf("%d %v", res.StatusCode, body)
	}
	deps := body["departures"].([]any)
	if body["station"].(map[string]any)["eva"] != "8005556" || len(deps) != 3 {
		t.Fatalf("body %v", body)
	}
	ice := deps[2].(map[string]any)
	if ice["number"] != "523" || ice["plannedTime"] != "2026-11-26T06:00:00+01:00" || ice["time"] != "2026-11-26T06:02:00+01:00" {
		t.Errorf("ICE %v", ice)
	}
	res, body = e.get(t, "/v1/station?name=Siegburg%2FBonn&lat=50.7936&lon=7.2034", true)
	if res.StatusCode != 200 || body["station"].(map[string]any)["name"] != "Siegburg/Bonn" ||
		res.Header.Get("Cache-Control") != "private, max-age=86400" {
		t.Errorf("%d %v", res.StatusCode, body)
	}
}

func TestBlockedUpstream(t *testing.T) {
	e := newEnv(t, berlin("2026-11-26 05:00"))
	e.up.status = 452
	path := "/v1/trip?eva=8005556&number=523&time=2026-11-26T05:45:00%2B01:00"
	for i := 0; i < 3; i++ {
		res, body := e.get(t, path, true)
		if res.StatusCode != 503 || body["error"] != "upstream_unavailable" || res.Header.Get("Retry-After") != "3600" {
			t.Errorf("%d: %d %v %q", i, res.StatusCode, body, res.Header.Get("Retry-After"))
		}
	}
	if e.up.count != 1 {
		t.Errorf("%d upstream requests while blocked", e.up.count)
	}
	res, body := e.get(t, "/v1/status", true)
	upstream := body["upstream"].(map[string]any)
	if res.StatusCode != 200 || upstream["state"] != "paused" || upstream["reason"] != "blocked" ||
		res.Header.Get("Cache-Control") != "no-store" {
		t.Errorf("status %d %v", res.StatusCode, body)
	}
}

func TestRateLimitPerToken(t *testing.T) {
	e := newEnv(t, berlin("2026-11-26 05:00"))
	limited := 0
	for i := 0; i < 70; i++ {
		res, _ := e.get(t, "/v1/status", true)
		if res.StatusCode == 429 {
			limited++
			if res.Header.Get("Retry-After") == "" {
				t.Error("no Retry-After")
			}
		}
	}
	if limited != 10 {
		t.Errorf("%d limited", limited)
	}
}

// A flood of wrong tokens is throttled, but never locks out the devices with a valid one.
func TestUnauthorizedFlood(t *testing.T) {
	e := newEnv(t, berlin("2026-11-26 05:00"))
	counts := map[int]int{}
	for i := 0; i < 50; i++ {
		req, _ := http.NewRequest("GET", e.srv.URL+"/v1/status", nil)
		req.Header.Set("Authorization", "Bearer "+strings.Repeat("w", 43))
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		res.Body.Close()
		counts[res.StatusCode]++
		if res, _ := e.get(t, "/v1/status", true); res.StatusCode != 200 {
			t.Fatalf("valid token during the flood, request %d: %d", i, res.StatusCode)
		}
	}
	// The clock stands still: the burst (20) gets 401, the rest 429.
	if counts[401] != 20 || counts[429] != 30 {
		t.Errorf("wrong tokens: %v", counts)
	}
}

func TestSanitize(t *testing.T) {
	err := &url.Error{Op: "Post", URL: "https://app.services-bahn.de/mob/zuglauf/2%7C%23VN", Err: io.ErrUnexpectedEOF}
	if got := sanitize(err); strings.Contains(got, "zuglauf") || !strings.Contains(got, "unexpected EOF") {
		t.Errorf("%q", got)
	}
}
