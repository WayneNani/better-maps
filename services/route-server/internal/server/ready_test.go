package server

import (
	"errors"
	"strings"
	"testing"

	"github.com/WayneNani/better-maps/services/route-server/internal/osrm"
	"github.com/WayneNani/better-maps/services/route-server/internal/ready"
)

func TestReady(t *testing.T) {
	e := newEnv(t, DefaultConfig())
	for range 5 {
		if w := e.do("GET", "/readyz", "", "", ""); w.Code != 200 || w.Body.String() != "ok\n" {
			t.Fatal(w.Code, w.Body)
		}
	}
	if len(e.router.calls) != 1 || len(e.router.calls[0]) != 2 {
		t.Errorf("OSRM requests %v", e.router.calls)
	}
	for _, err := range []error{osrm.ErrUpstream, osrm.ErrNoRoute, errors.New("x")} {
		e.router.err = err
		e.clock.advance(ready.TTL)
		if w := e.do("GET", "/readyz", "", "", ""); w.Code != 503 || w.Body.String() != "osrm\n" {
			t.Errorf("%v: %d %s", err, w.Code, w.Body)
		}
	}
	if w := e.do("GET", "/healthz", "", "", ""); w.Code != 200 {
		t.Error("healthz depends on OSRM")
	}
	if strings.Contains(e.logs.String(), "msg=request") {
		t.Error("monitoring requests logged")
	}
}
