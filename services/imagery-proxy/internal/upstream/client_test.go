package upstream

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestTileURL(t *testing.T) {
	c, err := NewClient("http://mapproxy:8080/", "webmercator", time.Second)
	if err != nil {
		t.Fatal(err)
	}
	if got := c.TileURL("aerial", 14, 8508, 5489); got != "http://mapproxy:8080/wmts/aerial/webmercator/14/8508/5489.jpeg" {
		t.Fatal(got)
	}
	c, _ = NewClient("http://host/prefix?x=1", "g", time.Second)
	if got := c.TileURL("a", 0, 0, 0); got != "http://host/prefix/wmts/a/g/0/0/0.jpeg" {
		t.Fatal(got)
	}
	for _, bad := range []string{"", "ftp://x", "http://", "::"} {
		if _, err := NewClient(bad, "g", time.Second); err == nil {
			t.Errorf("accepted %q", bad)
		}
	}
	if _, err := NewClient("http://x", "a/b", time.Second); err == nil {
		t.Error("grid with slash accepted")
	}
}

func TestTile(t *testing.T) {
	var status atomic.Int32
	status.Store(200)
	var contentType atomic.Value
	contentType.Store("image/jpeg")
	body := "\xff\xd8jpeg"
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/wmts/aerial/webmercator/3/2/1.jpeg" {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", contentType.Load().(string))
		w.WriteHeader(int(status.Load()))
		w.Write([]byte(body))
	}))
	defer srv.Close()
	c, _ := NewClient(srv.URL, "webmercator", time.Second)
	data, err := c.Tile(context.Background(), "aerial", 3, 2, 1)
	if err != nil || string(data) != body {
		t.Fatal(string(data), err)
	}
	if _, err := c.Tile(context.Background(), "aerial", 3, 2, 2); !errors.Is(err, ErrNotFound) {
		t.Fatal(err)
	}
	status.Store(500)
	_, err = c.Tile(context.Background(), "aerial", 3, 2, 1)
	if !errors.Is(err, ErrSource) || !strings.Contains(err.Error(), "500") {
		t.Fatal(err)
	}
	status.Store(200)
	contentType.Store("text/html")
	if _, err := c.Tile(context.Background(), "aerial", 3, 2, 1); err == nil {
		t.Fatal("html accepted")
	}
}

// A source that hangs (MapProxy does not answer in time) is a source error, an unreachable MapProxy is not.
func TestSourceErrors(t *testing.T) {
	release := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { <-release }))
	defer srv.Close()
	defer close(release)
	c, _ := NewClient(srv.URL, "webmercator", 30*time.Millisecond)
	if _, err := c.Tile(context.Background(), "aerial", 1, 0, 0); !errors.Is(err, ErrSource) {
		t.Errorf("client timeout: %v", err)
	}
	c, _ = NewClient(srv.URL, "webmercator", time.Minute)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Millisecond)
	defer cancel()
	if _, err := c.Tile(ctx, "aerial", 1, 0, 0); !errors.Is(err, ErrSource) {
		t.Errorf("deadline: %v", err)
	}
	c, _ = NewClient("http://127.0.0.1:1", "webmercator", time.Second)
	if _, err := c.Tile(context.Background(), "aerial", 1, 0, 0); err == nil || errors.Is(err, ErrSource) {
		t.Errorf("MapProxy unreachable: %v", err)
	}
}

func TestTileErrorsHideCoordinates(t *testing.T) {
	c, _ := NewClient("http://127.0.0.1:1", "webmercator", 200*time.Millisecond)
	_, err := c.Tile(context.Background(), "aerial", 14, 8508, 5489)
	if err == nil {
		t.Fatal("no error")
	}
	if strings.Contains(err.Error(), "8508") || strings.Contains(err.Error(), "5489") {
		t.Fatalf("error contains coordinates: %v", err)
	}
}

func TestTileTooLargeAndEmpty(t *testing.T) {
	var size atomic.Int64
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "image/jpeg")
		w.Write(make([]byte, size.Load()))
	}))
	defer srv.Close()
	c, _ := NewClient(srv.URL, "webmercator", 5*time.Second)
	size.Store(MaxTileBytes + 1)
	if _, err := c.Tile(context.Background(), "aerial", 1, 0, 0); err == nil {
		t.Fatal("oversized tile accepted")
	}
	size.Store(0)
	if _, err := c.Tile(context.Background(), "aerial", 1, 0, 0); err == nil {
		t.Fatal("empty tile accepted")
	}
}

func TestNoRedirects(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "http://example.org/", http.StatusFound)
	}))
	defer srv.Close()
	c, _ := NewClient(srv.URL, "webmercator", time.Second)
	if _, err := c.Tile(context.Background(), "aerial", 1, 0, 0); err == nil {
		t.Fatal("redirect followed")
	}
}
