package autobahn

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

// DefaultBaseURL is the production endpoint of the Autobahn API.
const DefaultBaseURL = "https://verkehr.autobahn.de/o/autobahn"

// maxBody limits the size of a single API response.
const maxBody = 32 << 20

// requestTimeout limits one request. The API normally answers within a second.
const requestTimeout = 20 * time.Second

// Client is a polite HTTP client for the Autobahn API. The starts of two requests are at least
// MinInterval apart, however many are under way; responses are revalidated with If-None-Match /
// If-Modified-Since.
type Client struct {
	BaseURL     string
	HTTP        *http.Client
	UserAgent   string
	MinInterval time.Duration

	mu    sync.Mutex
	last  time.Time // start of the latest request (may lie in the future: a reserved start)
	cache map[string]cached
}

type cached struct {
	etag, lastModified string
	body               []byte
}

// NewClient creates a client with sensible defaults.
func NewClient(baseURL, userAgent string, minInterval time.Duration) *Client {
	return &Client{
		BaseURL:     strings.TrimRight(baseURL, "/"),
		HTTP:        &http.Client{Timeout: requestTimeout},
		UserAgent:   userAgent,
		MinInterval: minInterval,
		cache:       map[string]cached{},
	}
}

// HTTPError is returned for unexpected HTTP status codes.
type HTTPError struct {
	Path   string
	Status int
}

func (e *HTTPError) Error() string { return fmt.Sprintf("autobahn: GET %s: HTTP %d", e.Path, e.Status) }

// wait reserves the next start and sleeps until then.
func (c *Client) wait(ctx context.Context) error {
	now := time.Now()
	c.mu.Lock()
	start := now
	if next := c.last.Add(c.MinInterval); c.MinInterval > 0 && !c.last.IsZero() && next.After(now) {
		start = next
	}
	c.last = start
	c.mu.Unlock()
	d := start.Sub(now)
	if d <= 0 {
		return ctx.Err()
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

// get fetches path (relative to BaseURL). A 304 answer returns the cached body.
func (c *Client) get(ctx context.Context, path string) ([]byte, error) {
	if err := c.wait(ctx); err != nil {
		return nil, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.BaseURL+path, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json")
	if c.UserAgent != "" {
		req.Header.Set("User-Agent", c.UserAgent)
	}
	c.mu.Lock()
	prev, hasPrev := c.cache[path]
	c.mu.Unlock()
	if hasPrev {
		if prev.etag != "" {
			req.Header.Set("If-None-Match", prev.etag)
		}
		if prev.lastModified != "" {
			req.Header.Set("If-Modified-Since", prev.lastModified)
		}
	}
	resp, err := c.HTTP.Do(req)
	if err != nil {
		return nil, fmt.Errorf("autobahn: GET %s: %w", path, err)
	}
	defer resp.Body.Close()
	switch {
	case resp.StatusCode == http.StatusNotModified && hasPrev:
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		return prev.body, nil
	case resp.StatusCode != http.StatusOK:
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		return nil, &HTTPError{Path: path, Status: resp.StatusCode}
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxBody))
	if err != nil {
		return nil, fmt.Errorf("autobahn: GET %s: %w", path, err)
	}
	etag, lm := resp.Header.Get("ETag"), resp.Header.Get("Last-Modified")
	c.mu.Lock()
	defer c.mu.Unlock()
	if etag != "" || lm != "" {
		c.cache[path] = cached{etag: etag, lastModified: lm, body: body}
	} else {
		delete(c.cache, path)
	}
	return body, nil
}

// Roads returns the list of road IDs, trimmed and without duplicates.
func (c *Client) Roads(ctx context.Context) ([]string, error) {
	body, err := c.get(ctx, "/")
	if err != nil {
		return nil, err
	}
	var rl RoadList
	if err := json.Unmarshal(body, &rl); err != nil {
		return nil, fmt.Errorf("autobahn: road list: %w", err)
	}
	seen := map[string]bool{}
	var roads []string
	for _, r := range rl.Roads {
		r = strings.TrimSpace(r)
		if r == "" || seen[r] {
			continue
		}
		seen[r] = true
		roads = append(roads, r)
	}
	return roads, nil
}

// Items returns the items of one service for one road.
func (c *Client) Items(ctx context.Context, road, service string) ([]Item, error) {
	path := "/" + url.PathEscape(strings.TrimSpace(road)) + "/services/" + url.PathEscape(service)
	body, err := c.get(ctx, path)
	if err != nil {
		return nil, err
	}
	items, err := DecodeItems(body, service)
	if err != nil {
		return nil, fmt.Errorf("autobahn: %s: %w", path, err)
	}
	return items, nil
}
