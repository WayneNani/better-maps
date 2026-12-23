package server

import (
	"io"
	"net/http"
	"testing"
)

func readyz(t *testing.T, e *env) (int, string) {
	t.Helper()
	res, err := http.Get(e.srv.URL + "/readyz")
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	b, _ := io.ReadAll(res.Body)
	return res.StatusCode, string(b)
}

func TestReady(t *testing.T) {
	e := newEnv(t, berlin("2026-11-26 05:00"))
	if code, body := readyz(t, e); code != 200 || body != "ok\n" {
		t.Error(code, body)
	}
	if e.up.count != 0 {
		t.Error("the check asked the DB")
	}
	e = newEnv(t, berlin("2026-11-26 05:00"))
	e.up.status = 452
	e.get(t, "/v1/trip?eva=8005556&number=523&time=2026-11-26T05:45:00%2B01:00", true)
	if code, body := readyz(t, e); code != 503 || body != "paused\n" {
		t.Error(code, body)
	}
}
