// Package vendo is a small client of the DB Navigator app endpoints ("vendo/movas", host
// app.services-bahn.de/mob): departure boards, train runs (Zuglauf) and station search.
//
// These endpoints are not an official, documented API. DB may change or block them at any time; strictly
// speaking, using them requires DB's permission. The request formats follow the community library
// db-vendo-client (https://github.com/public-transport/db-vendo-client, ISC license, v6.11.3, profile "dbnav")
// and requests recorded on 2026-12-03; no code of the library is used.
//
// The client sends an honest, generic User-Agent and uses Go's standard HTTP and TLS stack unchanged. DB blocks
// many third-party clients at its CDN (HTTP 452 "OPS_BLOCKED"); this client reports that as ErrBlocked and never
// tries to evade it (no fingerprint tweaks, no app User-Agent, no browser automation).
package vendo

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// DefaultBaseURL is the host of the DB Navigator app endpoints.
const DefaultBaseURL = "https://app.services-bahn.de/mob"

// Media types of the endpoints (they are part of the request contract).
const (
	typeBoard    = "application/x.db.vendo.mob.bahnhofstafeln.v2+json"
	typeTrip     = "application/x.db.vendo.mob.zuglauf.v2+json"
	typeLocation = "application/x.db.vendo.mob.location.v3+json"
)

// maxBody bounds the size of an answer (a long train run with polyline is ~200 KB).
const maxBody = 8 << 20

// RailProducts are the product classes of trains in location requests.
var RailProducts = []string{"HOCHGESCHWINDIGKEITSZUEGE", "INTERCITYUNDEUROCITYZUEGE", "INTERREGIOUNDSCHNELLZUEGE",
	"NAHVERKEHRSONSTIGEZUEGE", "SBAHNEN"}

// Berlin is the time zone of the request times.
var Berlin = mustZone("Europe/Berlin")

func mustZone(name string) *time.Location {
	loc, err := time.LoadLocation(name)
	if err != nil {
		panic(err)
	}
	return loc
}

// ErrBlocked means DB refused the client (HTTP 452/403 "OPS_BLOCKED" or "Access Denied"). Retrying soon does
// not help; the caller should pause for a long time.
var ErrBlocked = errors.New("vendo: blocked by DB")

// RateLimitedError is HTTP 429.
type RateLimitedError struct{ RetryAfter time.Duration }

func (e *RateLimitedError) Error() string { return "vendo: rate limited by DB" }

// StatusError is another non-200 answer. Code is the "code" of a JSON error body, if any (e.g. "FATAL").
type StatusError struct {
	Status int
	Code   string
}

func (e *StatusError) Error() string {
	if e.Code != "" {
		return fmt.Sprintf("vendo: HTTP %d (%s)", e.Status, e.Code)
	}
	return fmt.Sprintf("vendo: HTTP %d", e.Status)
}

// Temporary reports whether the error is on DB's side (5xx), as opposed to a request DB does not accept.
func (e *StatusError) Temporary() bool { return e.Status >= 500 && e.Code != "FATAL" }

// ErrBadResponse means the answer could not be read (not JSON, unexpected shape, too large).
var ErrBadResponse = errors.New("vendo: unexpected response")

// Config of a Client.
type Config struct {
	BaseURL   string // DefaultBaseURL if empty
	UserAgent string // required: honest and generic, e.g. "better-maps-db-overlay/1.0 (self-hosted; unofficial client)"
	Language  string // Accept-Language, e.g. "en,de"
	Timeout   time.Duration
	// HTTPClient may be nil (a standard client with Timeout).
	HTTPClient *http.Client
}

// Client talks to the endpoints. It is safe for concurrent use.
type Client struct {
	base string
	ua   string
	lang string
	http *http.Client
}

// New returns a client.
func New(cfg Config) (*Client, error) {
	if strings.TrimSpace(cfg.UserAgent) == "" {
		return nil, errors.New("vendo: a User-Agent is required")
	}
	base := strings.TrimRight(cfg.BaseURL, "/")
	if base == "" {
		base = DefaultBaseURL
	}
	if u, err := url.Parse(base); err != nil || (u.Scheme != "https" && u.Scheme != "http") || u.Host == "" {
		return nil, fmt.Errorf("vendo: invalid base URL %q", cfg.BaseURL)
	}
	hc := cfg.HTTPClient
	if hc == nil {
		timeout := cfg.Timeout
		if timeout <= 0 {
			timeout = 10 * time.Second
		}
		hc = &http.Client{Timeout: timeout}
	}
	lang := cfg.Language
	if lang == "" {
		lang = "en,de"
	}
	return &Client{base: base, ua: cfg.UserAgent, lang: lang, http: hc}, nil
}

// Board returns the departures of the station with the given location id (see Location.ID) in the hour after
// when. DB lists the trains by their planned time (its current timetable, including short-notice changes).
func (c *Client) Board(ctx context.Context, locationID string, when time.Time) ([]BoardEntry, error) {
	t := when.In(Berlin)
	body := map[string]any{
		"anfragezeit":        t.Format("15:04"),
		"datum":              t.Format("2006-01-02"),
		"ursprungsBahnhofId": locationID,
		"verkehrsmittel":     []string{"ALL"},
	}
	var raw rawBoard
	if err := c.do(ctx, http.MethodPost, "/bahnhofstafel/abfahrt", typeBoard, body, &raw); err != nil {
		return nil, err
	}
	out := make([]BoardEntry, 0, len(raw.Positions))
	for _, p := range raw.Positions {
		if e, ok := p.parse(); ok {
			out = append(out, e)
		}
	}
	return out, nil
}

// Trip returns the run of a train by its id (BoardEntry.TripID).
func (c *Client) Trip(ctx context.Context, id string) (*Trip, error) {
	if !ValidTripID(id) {
		return nil, fmt.Errorf("vendo: invalid trip id")
	}
	var raw rawTrip
	if err := c.do(ctx, http.MethodGet, "/zuglauf/"+url.PathEscape(id), typeTrip, nil, &raw); err != nil {
		return nil, err
	}
	t := raw.parse(id)
	return &t, nil
}

// Search finds stations by name.
func (c *Client) Search(ctx context.Context, term string, max int) ([]Location, error) {
	body := map[string]any{"locationTypes": []string{"ST"}, "searchTerm": term, "maxResults": max}
	var raw []rawLocation
	if err := c.do(ctx, http.MethodPost, "/location/search", typeLocation, body, &raw); err != nil {
		return nil, err
	}
	return parseLocations(raw), nil
}

// Nearby finds stations within radius meters (at most 10000) that serve one of the products.
func (c *Client) Nearby(ctx context.Context, lat, lon float64, radius, max int, products []string) ([]Location, error) {
	body := map[string]any{
		"area":       map[string]any{"coordinates": map[string]float64{"latitude": lat, "longitude": lon}, "radius": radius},
		"maxResults": max,
		"products":   products,
	}
	var raw []rawLocation
	if err := c.do(ctx, http.MethodPost, "/location/nearby", typeLocation, body, &raw); err != nil {
		return nil, err
	}
	return parseLocations(raw), nil
}

func (c *Client) do(ctx context.Context, method, path, mediaType string, body any, out any) error {
	var reader io.Reader
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			return err
		}
		reader = bytes.NewReader(b)
	}
	req, err := http.NewRequestWithContext(ctx, method, c.base+path, reader)
	if err != nil {
		return err
	}
	req.Header.Set("Accept", mediaType)
	if body != nil {
		req.Header.Set("Content-Type", mediaType)
	}
	req.Header.Set("Accept-Language", c.lang)
	req.Header.Set("User-Agent", c.ua)
	// The app sends a random id per request; it carries no information about the client.
	req.Header.Set("X-Correlation-ID", randomID()+"_"+randomID())

	res, err := c.http.Do(req)
	if err != nil {
		return err
	}
	defer res.Body.Close()
	data, err := io.ReadAll(io.LimitReader(res.Body, maxBody+1))
	if err != nil {
		return err
	}
	if len(data) > maxBody {
		return fmt.Errorf("%w: body too large", ErrBadResponse)
	}
	if res.StatusCode != http.StatusOK {
		return statusError(res, data)
	}
	if ct := res.Header.Get("Content-Type"); ct != "" {
		if mt, _, err := mime.ParseMediaType(ct); err != nil || !strings.HasSuffix(mt, "json") {
			return fmt.Errorf("%w: content type %q", ErrBadResponse, ct)
		}
	}
	if err := json.Unmarshal(data, out); err != nil {
		return fmt.Errorf("%w: %v", ErrBadResponse, err)
	}
	return nil
}

func statusError(res *http.Response, data []byte) error {
	var e struct {
		Code string `json:"code"`
	}
	_ = json.Unmarshal(data, &e)
	switch {
	case e.Code == "OPS_BLOCKED", res.StatusCode == 452,
		res.StatusCode == http.StatusForbidden && bytes.Contains(data, []byte("Access Denied")):
		return ErrBlocked
	case res.StatusCode == http.StatusTooManyRequests:
		return &RateLimitedError{RetryAfter: retryAfter(res.Header.Get("Retry-After"))}
	}
	code := e.Code
	if len(code) > 40 {
		code = code[:40]
	}
	return &StatusError{Status: res.StatusCode, Code: code}
}

func retryAfter(v string) time.Duration {
	if s, err := strconv.Atoi(strings.TrimSpace(v)); err == nil && s > 0 {
		return time.Duration(s) * time.Second
	}
	return 0
}

func randomID() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	b[6] = b[6]&0x0f | 0x40 // UUID version 4
	b[8] = b[8]&0x3f | 0x80
	h := hex.EncodeToString(b)
	return h[0:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:20] + "-" + h[20:32]
}
