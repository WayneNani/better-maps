package server

import (
	"errors"
	"net/http/httptest"
	"slices"
	"testing"

	"github.com/WayneNani/better-maps/services/imagery-proxy/internal/ready"
	"github.com/WayneNani/better-maps/services/imagery-proxy/internal/tilecache"
)

func TestReady(t *testing.T) {
	e := newEnv(t, DefaultConfig())
	h := e.srv.Handler()
	check := func(code int, body string) {
		t.Helper()
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequest("GET", "/readyz", nil))
		if w.Code != code || w.Body.String() != body {
			t.Errorf("%d %q, want %d %q", w.Code, w.Body, code, body)
		}
	}
	check(200, "ok\n")
	check(200, "ok\n")
	// Only the empty tile that needs no imagery source, once.
	if !slices.Equal(e.tiles.layers, []string{"aerial_dop"}) || e.tiles.calls[0] != (tilecache.Key{}) {
		t.Errorf("requests %v %v", e.tiles.layers, e.tiles.calls)
	}
	e.tiles.err = errors.New("connection refused")
	e.clock.advance(ready.TTL)
	check(503, "mapproxy\n")
	if e.cache.puts != 0 {
		t.Error("test tile cached")
	}
}
