package server

import (
	"bytes"
	"context"
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/WayneNani/better-maps/services/crowd-traffic/internal/ohttp"
)

type addHeader struct{ name, value string }

func (a addHeader) RoundTrip(r *http.Request) (*http.Response, error) {
	r = r.Clone(r.Context())
	r.Header.Set(a.name, a.value)
	return http.DefaultTransport.RoundTrip(r)
}

func TestRelaySecret(t *testing.T) {
	secret, next := strings.Repeat("s", 40), strings.Repeat("n", 40)
	e := newEnv(t, func(c *Config) {
		c.RelaySecrets = []string{secret, next}
		c.RateLimit, c.RateBurst = 0.001, 3
	})
	ctx := context.Background()
	// Past the relay: rejected, without using up the global rate limit.
	for _, bad := range []string{"", secret + "x", strings.Repeat("x", 40), secret + "," + next} {
		for range 5 {
			req, _ := http.NewRequest("POST", e.http.URL+"/gateway", strings.NewReader("x"))
			req.Header.Set("Content-Type", ohttp.ContentTypeRequest)
			if bad != "" {
				req.Header.Set(RelaySecretHeader, bad)
			}
			resp, err := http.DefaultClient.Do(req)
			if err != nil {
				t.Fatal(err)
			}
			resp.Body.Close()
			if resp.StatusCode != http.StatusForbidden {
				t.Fatalf("%q: %d", bad, resp.StatusCode)
			}
		}
	}
	// Through the relay, with the old and the new secret.
	for _, s := range []string{secret, next} {
		e.sender.HTTP = &http.Client{Transport: addHeader{RelaySecretHeader, s}}
		if err := e.sender.Send(ctx, reports(t0, 3, 0)); err != nil {
			t.Fatal(err)
		}
	}
	h := e.srv.Health()
	if h.Gateway.BundlesAccepted != 2 || h.Gateway.RelayRejected != 20 || h.Gateway.RateLimited != 0 {
		t.Errorf("counters %+v", h.Gateway)
	}
	if bytes.Contains(e.logs.Bytes(), []byte(secret)) {
		t.Error("secret in the log")
	}
}

func TestExportToken(t *testing.T) {
	token := strings.Repeat("t", 40)
	get := func(e *env, path, auth string) int {
		req, _ := http.NewRequest("GET", e.http.URL+path, nil)
		if auth != "" {
			req.Header.Set("Authorization", auth)
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		return resp.StatusCode
	}
	open, closed := newEnv(t, nil), newEnv(t, func(c *Config) { c.ExportTokens = []string{token} })
	for _, path := range []string{"/v1/segments", "/v1/traff"} {
		if code := get(open, path, ""); code != 200 {
			t.Errorf("open %s: %d", path, code)
		}
		for auth, want := range map[string]int{"": 401, "Bearer wrong": 401, "Basic " + token: 401, token: 401,
			"Bearer " + token: 200, "bearer " + token: 200} {
			if code := get(closed, path, auth); code != want {
				t.Errorf("%s %q: %d, want %d", path, auth, code, want)
			}
		}
	}
	if code := get(closed, "/ohttp-keys", ""); code != 200 {
		t.Errorf("keys: %d", code)
	}
}

// Whoever adds reports of their own must not learn from the export how many others there were.
func TestExportHidesTheExactCount(t *testing.T) {
	export := func(n int) string {
		e := newEnv(t, nil)
		for range n {
			if err := e.sender.Send(context.Background(), reports(t0, 1, 0)); err != nil {
				t.Fatal(err)
			}
		}
		e.clock.Set(t0.Add(20 * time.Minute))
		e.srv.Tick()
		resp, err := http.Get(e.http.URL + "/v1/segments")
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var b bytes.Buffer
		b.ReadFrom(resp.Body)
		return b.String()
	}
	eleven := export(11)
	if !strings.Contains(eleven, `"reports": 10,`) {
		t.Fatal(eleven)
	}
	if twelve := export(12); twelve != eleven {
		t.Errorf("11 and 12 equal reports differ:\n%s\n%s", eleven, twelve)
	}
	if export(9) == eleven {
		t.Error("nothing published in this test")
	}
}
