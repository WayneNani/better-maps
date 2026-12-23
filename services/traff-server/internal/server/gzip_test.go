package server

import (
	"bytes"
	"compress/gzip"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/WayneNani/better-maps/services/traff-server/internal/auth"
)

func TestGzip(t *testing.T) {
	e := newEnv(t, 0)
	e.store.Replace("autobahn", fixtureMessages(t, t0, "A7_warning", "A9_roadworks"), t0)
	poll := `<request operation="POLL"><filter_list><filter bbox="47 5 56 16"/></filter_list></request>`
	do := func(method, path, body, encoding string) (*http.Response, []byte) {
		t.Helper()
		req, _ := http.NewRequest(method, e.http.URL+path, strings.NewReader(body))
		req.Header.Set("Accept-Encoding", encoding) // turns off the transparent decompression
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		data, err := io.ReadAll(resp.Body)
		if err != nil {
			t.Fatal(err)
		}
		if resp.Header.Get("Vary") != "Accept-Encoding" {
			t.Errorf("%s %s: Vary %q", path, encoding, resp.Header.Get("Vary"))
		}
		return resp, data
	}
	_, plain := do("POST", "/", poll, "identity")
	if len(plain) < 2*minGzipBytes {
		t.Fatalf("only %d bytes, not a useful test", len(plain))
	}
	resp, packed := do("POST", "/", poll, "br, gzip;q=0.8")
	if resp.Header.Get("Content-Encoding") != "gzip" || resp.Header.Get("Content-Type") != "application/xml; charset=utf-8" {
		t.Fatal(resp.Header)
	}
	zr, err := gzip.NewReader(bytes.NewReader(packed))
	if err != nil {
		t.Fatal(err)
	}
	unpacked, err := io.ReadAll(zr)
	if err != nil || !bytes.Equal(unpacked, plain) {
		t.Errorf("different content (%v)", err)
	}
	if len(packed)*2 > len(plain) {
		t.Errorf("%d of %d bytes", len(packed), len(plain))
	}
	for _, enc := range []string{"gzip;q=0", "br", ""} {
		if resp, data := do("POST", "/", poll, enc); resp.Header.Get("Content-Encoding") != "" || !bytes.Equal(data, plain) {
			t.Errorf("%q: compressed", enc)
		}
	}
	// Small answers stay as they are.
	if resp, _ := do("GET", "/status", "", "gzip"); resp.Header.Get("Content-Encoding") != "" {
		t.Error("small answer compressed")
	}
}

// The limit per device goes by the token.
func TestSubscriptionsPerToken(t *testing.T) {
	e := newEnv(t, 0)
	e.subs.SetMaxPerOwner(2)
	pixel, tablet := strings.Repeat("p", 43), strings.Repeat("t", 43)
	tokens, err := auth.Parse(strings.NewReader(auth.HashLine("pixel", pixel) + "\n" + auth.HashLine("tablet", tablet)))
	if err != nil {
		t.Fatal(err)
	}
	e.srv.Tokens = tokens
	h := e.srv.Handler()
	post := func(token, body string) string {
		r := httptest.NewRequest("POST", "/", strings.NewReader(body))
		r.Header.Set("Authorization", "Bearer "+token)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		return w.Body.String()
	}
	post(tablet, subscribeReq("52 13 53 14")) // SUB0001
	for range 4 {                             // SUB0002-SUB0005
		e.now = e.now.Add(time.Second)
		post(pixel, subscribeReq("52 13 53 14"))
	}
	for i, want := range []bool{true, false, false, true, true} {
		body := post(tablet, fmt.Sprintf(`<request operation="HEARTBEAT" subscription_id="SUB%04d"/>`, i+1))
		if got := strings.Contains(body, `status="OK"`); got != want {
			t.Errorf("subscription %d alive: %v, want %v (%s)", i+1, got, want, body)
		}
	}
}
