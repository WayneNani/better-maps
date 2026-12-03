package main

import (
	"bytes"
	"context"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/WayneNani/better-maps/services/db-overlay/internal/auth"
)

func noEnv(string) string { return "" }

func TestTokenCommand(t *testing.T) {
	var out bytes.Buffer
	if err := run(context.Background(), []string{"token", "pixel-9"}, noEnv, &out, io.Discard); err != nil {
		t.Fatal(err)
	}
	var token, line string
	for _, l := range strings.Split(strings.TrimSpace(out.String()), "\n") {
		if v, ok := strings.CutPrefix(l, "token="); ok {
			token = v
		}
		if v, ok := strings.CutPrefix(l, "line="); ok {
			line = v
		}
	}
	store, err := auth.Parse(strings.NewReader(line))
	if err != nil {
		t.Fatal(err)
	}
	if label, ok := store.Lookup(token); !ok || label != "pixel-9" {
		t.Fatalf("generated token not accepted: %q %v", label, ok)
	}
	if strings.Contains(line, token) {
		t.Fatal("token file line contains the token")
	}
}

func TestTokenCommandRejectsBadLabels(t *testing.T) {
	for _, args := range [][]string{{"token"}, {"token", "a b"}, {"token", "x", "y"}, {"token", strings.Repeat("l", 33)}} {
		if err := run(context.Background(), args, noEnv, io.Discard, io.Discard); err == nil {
			t.Errorf("%v accepted", args)
		}
	}
}

func TestServeNeedsTokenFile(t *testing.T) {
	err := run(context.Background(), nil, noEnv, io.Discard, io.Discard)
	if err == nil || !strings.Contains(err.Error(), "token file") {
		t.Fatalf("err = %v", err)
	}
	err = run(context.Background(), nil, func(k string) string {
		return map[string]string{"DBO_TOKENS_FILE": "/nonexistent/tokens"}[k]
	}, io.Discard, io.Discard)
	if err == nil {
		t.Fatal("missing token file accepted")
	}
}

// The server starts, answers /healthz, rejects requests without a token and stops on cancellation. DB is never
// contacted (the upstream URL points to a closed port).
func TestServeAndShutdown(t *testing.T) {
	dir := t.TempDir()
	tokens := filepath.Join(dir, "tokens")
	os.WriteFile(tokens, []byte(auth.HashLine("pixel", "test-token-0123456789abcdef")+"\n"), 0o600)
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := l.Addr().String()
	l.Close()
	env := map[string]string{"DBO_TOKENS_FILE": tokens, "DBO_LISTEN": addr, "DBO_UPSTREAM_URL": "http://127.0.0.1:9/mob"}
	ctx, cancel := context.WithCancel(context.Background())
	var logs bytes.Buffer
	done := make(chan error, 1)
	go func() { done <- run(ctx, nil, func(k string) string { return env[k] }, io.Discard, &logs) }()

	var res *http.Response
	for i := 0; i < 100; i++ {
		if res, err = http.Get("http://" + addr + "/healthz"); err == nil {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if err != nil || res.StatusCode != 200 {
		t.Fatalf("healthz: %v %v", res, err)
	}
	res, err = http.Get("http://" + addr + "/v1/departures?eva=8000207")
	if err != nil || res.StatusCode != 401 {
		t.Fatalf("without token: %v %v", res, err)
	}
	cancel()
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("no shutdown")
	}
	if !strings.Contains(logs.String(), "listening") {
		t.Errorf("log %s", logs.String())
	}
}
