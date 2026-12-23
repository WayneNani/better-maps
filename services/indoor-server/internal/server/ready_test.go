package server

import (
	"net/http/httptest"
	"testing"

	"github.com/WayneNani/better-maps/services/indoor-server/internal/ready"
)

func TestReady(t *testing.T) {
	e := newEnv(t, DefaultConfig())
	h := e.srv.Handler()
	check := func(code int, body string) {
		t.Helper()
		e.clock.advance(ready.TTL)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequest("GET", "/readyz", nil))
		if w.Code != code || w.Body.String() != body {
			t.Errorf("%d %q, want %d %q", w.Code, w.Body, code, body)
		}
	}
	check(200, "ok\n")
	ds := e.srv.Data()
	e.srv.SetData(nil)
	check(503, "no_data\n")
	e.srv.SetData(ds)
	check(200, "ok\n")
}
