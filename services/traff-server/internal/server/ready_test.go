package server

import (
	"io"
	"net/http"
	"testing"
	"time"

	"github.com/WayneNani/better-maps/services/traff-server/internal/source"
)

func TestReady(t *testing.T) {
	fresh, starting := source.Status{Name: "autobahn", LastSuccess: t0}, source.Status{Name: "nrw"}
	stale := source.Status{Name: "nrw", LastSuccess: t0.Add(-2 * time.Hour), Stale: true}
	never := source.Status{Name: "nrw", Stale: true}
	for _, c := range []struct {
		sources []source.Status
		code    int
		body    string
	}{
		{nil, 200, "ok\n"},
		{[]source.Status{fresh}, 200, "ok\n"},
		{[]source.Status{fresh, starting}, 503, "starting\n"},
		{[]source.Status{fresh, stale}, 503, "stale\n"},
		{[]source.Status{starting, never}, 503, "stale\n"},
	} {
		e := newEnv(t, 0)
		e.srv.Status = func() []source.Status { return c.sources }
		res, err := http.Get(e.http.URL + "/readyz")
		if err != nil {
			t.Fatal(err)
		}
		b, _ := io.ReadAll(res.Body)
		res.Body.Close()
		if res.StatusCode != c.code || string(b) != c.body {
			t.Errorf("%v: %d %q", c.sources, res.StatusCode, b)
		}
	}
}
