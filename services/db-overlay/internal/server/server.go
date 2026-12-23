// Package server implements the HTTP interface of the DB overlay for the app:
//
//	GET /v1/departures?eva=|name=&lat=&lon=[&when=RFC3339][&duration=min]   departures of a station (≤ 60 min)
//	GET /v1/trip?id=<DB trip id>                                              run of a train
//	GET /v1/trip?train=ICE%20523|number=523[&category=ICE][&date=yyyy-mm-dd]&time=RFC3339&eva=|name=&lat=&lon=
//	                                                                          run of a train found at a station
//	GET /v1/station?eva=|name=&lat=&lon=                                      DB station of a stop
//	GET /v1/status                                                            upstream state and caches
//	GET /healthz                                                              "ok" (no token, no information)
//	GET /readyz                                                               "ok" or 503 "paused" (no token)
//
// All /v1 endpoints need a Bearer token. Errors are JSON objects {"error": "<code>"} (400 bad_request with a fixed
// "message", 401 unauthorized, 404 not_found, 405 method_not_allowed, 429 rate_limited, 502 upstream_error,
// 503 upstream_unavailable or upstream_busy with Retry-After).
//
// Privacy: the server logs method, a path class, status, latency, bytes and the label of the token; never the
// token, stations, trains, times or the client address.
package server

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"math"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/WayneNani/better-maps/services/db-overlay/internal/auth"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/guard"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/overlay"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/ratelimit"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/ready"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/vendo"
)

// Source names the data source in the answers.
const Source = "DB Navigator (inoffiziell)"

// Config holds the limits of the server.
type Config struct {
	// Per token: RatePerMinute requests per minute on average, up to RateBurst at once.
	RatePerMinute float64
	RateBurst     int
	// Requests with a wrong token, all clients together: above it 429 instead of 401. Valid tokens are never
	// affected.
	UnauthorizedPerSecond float64
	UnauthorizedBurst     int
}

// DefaultConfig returns the production limits. A connection list with five connections asks for up to about ten
// trains, a departure board for one station.
func DefaultConfig() Config {
	return Config{RatePerMinute: 120, RateBurst: 60, UnauthorizedPerSecond: 5, UnauthorizedBurst: 20}
}

// Server is the HTTP handler.
type Server struct {
	cfg    Config
	tokens *auth.Store
	svc    *overlay.Service
	log    *slog.Logger
	now    func() time.Time
	perTok *ratelimit.Limiter
	unauth *ratelimit.Limiter
}

// New returns a server. now may be nil (time.Now).
func New(cfg Config, tokens *auth.Store, svc *overlay.Service, logger *slog.Logger, now func() time.Time) *Server {
	if now == nil {
		now = time.Now
	}
	return &Server{cfg: cfg, tokens: tokens, svc: svc, log: logger, now: now,
		perTok: ratelimit.New(cfg.RatePerMinute/60, cfg.RateBurst, now),
		unauth: ratelimit.New(cfg.UnauthorizedPerSecond, cfg.UnauthorizedBurst, now)}
}

// Prune drops idle rate limit buckets; call it now and then.
func (s *Server) Prune() {
	s.perTok.Prune()
	s.unauth.Prune()
	s.svc.Guard().Prune()
}

// ready tells whether requests to the DB are possible at the moment. It never asks the DB itself.
func (s *Server) ready(context.Context) string {
	if s.svc.Guard().Status().State != "ok" {
		return "paused"
	}
	return ""
}

// Handler returns the HTTP handler.
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/v1/departures", s.authorized(s.handleDepartures))
	mux.HandleFunc("/v1/trip", s.authorized(s.handleTrip))
	mux.HandleFunc("/v1/station", s.authorized(s.handleStation))
	mux.HandleFunc("/v1/status", s.authorized(s.handleStatus))
	mux.HandleFunc("/healthz", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet && r.Method != http.MethodHead {
			w.Header().Set("Allow", "GET, HEAD")
			writeError(w, http.StatusMethodNotAllowed, "method_not_allowed")
			return
		}
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
		io.WriteString(w, "ok\n")
	})
	mux.Handle("/readyz", ready.New(s.ready, s.now))
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) { writeError(w, http.StatusNotFound, "not_found") })
	return s.logRequests(mux)
}

type ctxKey struct{}

type requestInfo struct {
	device string
	reason string
}

type statusWriter struct {
	http.ResponseWriter
	status int
	bytes  int
}

func (w *statusWriter) WriteHeader(code int) {
	if w.status == 0 {
		w.status = code
	}
	w.ResponseWriter.WriteHeader(code)
}

func (w *statusWriter) Write(b []byte) (int, error) {
	if w.status == 0 {
		w.status = http.StatusOK
	}
	n, err := w.ResponseWriter.Write(b)
	w.bytes += n
	return n, err
}

func (s *Server) logRequests(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		info := &requestInfo{device: "-"}
		sw := &statusWriter{ResponseWriter: w}
		next.ServeHTTP(sw, r.WithContext(context.WithValue(r.Context(), ctxKey{}, info)))
		if r.URL.Path == "/healthz" || r.URL.Path == "/readyz" {
			return
		}
		attrs := []any{"method", r.Method, "path", logPath(r.URL.Path), "status", sw.status,
			"ms", time.Since(start).Milliseconds(), "device", info.device, "bytes", sw.bytes}
		if info.reason != "" {
			attrs = append(attrs, "reason", info.reason)
		}
		s.log.Info("request", attrs...)
	})
}

// logPath keeps whatever a client puts into unknown paths out of the log (the query is never logged).
func logPath(p string) string {
	switch p {
	case "/v1/departures":
		return "departures"
	case "/v1/trip":
		return "trip"
	case "/v1/station":
		return "station"
	case "/v1/status":
		return "status"
	}
	return "other"
}

func info(r *http.Request) *requestInfo {
	if i, ok := r.Context().Value(ctxKey{}).(*requestInfo); ok {
		return i
	}
	return &requestInfo{}
}

// authorized checks method, token and rate limit before the handler runs.
func (s *Server) authorized(h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		ri := info(r)
		if r.Method != http.MethodGet && r.Method != http.MethodHead {
			w.Header().Set("Allow", "GET, HEAD")
			writeError(w, http.StatusMethodNotAllowed, "method_not_allowed")
			return
		}
		// Authentication first: without a valid token nothing else is looked at.
		label, ok := "", false
		if token, err := auth.BearerToken(r); err == nil {
			label, ok = s.tokens.Lookup(token)
			// Only failures are limited: a flood of wrong tokens must not lock out the valid ones. A lookup
			// costs one hash, less than writing the answer.
			if !ok {
				if allowed, _ := s.unauth.Allow("probe"); !allowed {
					ri.reason = "unauthorized_flood"
					writeRetry(w, http.StatusTooManyRequests, "rate_limited", time.Second)
					return
				}
			}
		}
		if !ok {
			ri.reason = "auth"
			w.Header().Set("WWW-Authenticate", `Bearer realm="db-overlay"`)
			writeError(w, http.StatusUnauthorized, "unauthorized")
			return
		}
		ri.device = label
		if allowed, wait := s.perTok.Allow(label); !allowed {
			ri.reason = "rate_limit"
			writeRetry(w, http.StatusTooManyRequests, "rate_limited", wait)
			return
		}
		h(w, r.WithContext(guard.WithClient(r.Context(), label)))
	}
}

// stationQuery reads eva, name, lat and lon.
func stationQuery(r *http.Request) (overlay.StationQuery, error) {
	q := r.URL.Query()
	sq := overlay.StationQuery{EVA: strings.TrimSpace(q.Get("eva")), Name: strings.TrimSpace(q.Get("name"))}
	lat, lon := q.Get("lat"), q.Get("lon")
	if lat != "" || lon != "" {
		la, errLa := strconv.ParseFloat(lat, 64)
		lo, errLo := strconv.ParseFloat(lon, 64)
		if errLa != nil || errLo != nil || math.IsNaN(la) || math.IsNaN(lo) {
			return sq, &overlay.ErrInvalid{Msg: "lat and lon must be numbers"}
		}
		sq = sq.WithCoords(la, lo)
	}
	return sq, sq.Validate()
}

func parseTime(v string) (time.Time, error) {
	t, err := time.Parse(time.RFC3339, strings.TrimSpace(v))
	if err != nil {
		return time.Time{}, &overlay.ErrInvalid{Msg: "times must be RFC 3339, e.g. 2026-11-26T05:45:00+01:00"}
	}
	return t, nil
}

func (s *Server) handleDepartures(w http.ResponseWriter, r *http.Request) {
	sq, err := stationQuery(r)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	q := r.URL.Query()
	when := s.now()
	if v := q.Get("when"); v != "" {
		if when, err = parseTime(v); err != nil {
			s.fail(w, r, err)
			return
		}
	}
	duration := overlay.MaxDuration
	if v := q.Get("duration"); v != "" {
		m, err := strconv.Atoi(v)
		if err != nil {
			s.fail(w, r, &overlay.ErrInvalid{Msg: "duration must be minutes"})
			return
		}
		duration = time.Duration(m) * time.Minute
	}
	st, deps, err := s.svc.Departures(r.Context(), sq, when, duration)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	writeJSON(w, r, 30, map[string]any{"station": st, "departures": deps, "source": Source})
}

func (s *Server) handleTrip(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	if id := q.Get("id"); id != "" {
		trip, err := s.svc.TripByID(r.Context(), id)
		if err != nil {
			s.fail(w, r, err)
			return
		}
		writeJSON(w, r, 30, map[string]any{"trip": trip, "stationStop": -1, "source": Source})
		return
	}
	sq, err := stationQuery(r)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	tq := overlay.TrainQuery{Number: q.Get("number"), Category: q.Get("category"), Date: q.Get("date")}
	if train := q.Get("train"); train != "" {
		if len(train) > 40 {
			s.fail(w, r, &overlay.ErrInvalid{Msg: "train too long"})
			return
		}
		cat, num := overlay.ParseTrain(train)
		if tq.Number == "" {
			tq.Number = num
		}
		if tq.Category == "" {
			tq.Category = cat
		}
	}
	if tq.Date != "" {
		if _, err := time.Parse("2006-01-02", tq.Date); err != nil {
			s.fail(w, r, &overlay.ErrInvalid{Msg: "date must be yyyy-mm-dd"})
			return
		}
	}
	if len(tq.Category) > 10 {
		s.fail(w, r, &overlay.ErrInvalid{Msg: "category too long"})
		return
	}
	if v := q.Get("time"); v != "" {
		if tq.Time, err = parseTime(v); err != nil {
			s.fail(w, r, err)
			return
		}
	}
	res, err := s.svc.FindTrip(r.Context(), sq, tq)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	writeJSON(w, r, 30, map[string]any{"trip": res.Trip, "stationStop": res.StationStop, "source": Source})
}

func (s *Server) handleStation(w http.ResponseWriter, r *http.Request) {
	sq, err := stationQuery(r)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	st, err := s.svc.Station(r.Context(), sq)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	writeJSON(w, r, 86400, map[string]any{"station": st, "source": Source})
}

func (s *Server) handleStatus(w http.ResponseWriter, r *http.Request) {
	caches := map[string]map[string]uint64{}
	for name, st := range s.svc.CacheStats() {
		caches[name] = map[string]uint64{"entries": st[0], "hits": st[1], "misses": st[2]}
	}
	writeJSON(w, r, 0, map[string]any{"upstream": s.svc.Guard().Status(), "caches": caches})
}

// fail maps service errors to HTTP answers.
func (s *Server) fail(w http.ResponseWriter, r *http.Request, err error) {
	ri := info(r)
	var invalid *overlay.ErrInvalid
	var paused *guard.PausedError
	var status *vendo.StatusError
	switch {
	case errors.As(err, &invalid):
		ri.reason = "invalid"
		writeJSONStatus(w, http.StatusBadRequest, map[string]string{"error": "bad_request", "message": invalid.Msg})
	case errors.Is(err, overlay.ErrNotFound):
		ri.reason = "not_found"
		w.Header().Set("Cache-Control", "private, max-age=30")
		writeError(w, http.StatusNotFound, "not_found")
	case errors.As(err, &paused):
		ri.reason = "paused_" + paused.Reason
		writeRetry(w, http.StatusServiceUnavailable, "upstream_unavailable", paused.Until.Sub(s.now()))
	case errors.Is(err, guard.ErrBusy):
		ri.reason = "upstream_busy"
		writeRetry(w, http.StatusServiceUnavailable, "upstream_busy", 5*time.Second)
	case errors.Is(err, vendo.ErrBlocked):
		ri.reason = "blocked"
		writeRetry(w, http.StatusServiceUnavailable, "upstream_unavailable", time.Hour)
	case errors.Is(err, context.Canceled):
		ri.reason = "client_gone"
		writeError(w, 499, "client_closed_request")
	case errors.As(err, &status):
		ri.reason = "upstream_" + strconv.Itoa(status.Status)
		writeError(w, http.StatusBadGateway, "upstream_error")
	default:
		ri.reason = "upstream"
		s.log.Warn("upstream error", "error", sanitize(err))
		writeError(w, http.StatusBadGateway, "upstream_error")
	}
}

// sanitize removes URLs from errors (they would contain trip ids or station names).
func sanitize(err error) string {
	msg := err.Error()
	if i := strings.Index(msg, "http"); i >= 0 {
		if j := strings.Index(msg[i:], "\": "); j >= 0 {
			return msg[:i] + "[url]" + msg[i+j+1:]
		}
		return msg[:i] + "[url]"
	}
	return msg
}

func writeJSON(w http.ResponseWriter, r *http.Request, maxAge int, v any) {
	if maxAge > 0 {
		w.Header().Set("Cache-Control", "private, max-age="+strconv.Itoa(maxAge))
	} else {
		w.Header().Set("Cache-Control", "no-store")
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	body, err := json.Marshal(v)
	if err != nil { // cannot happen with the types used here
		writeError(w, http.StatusInternalServerError, "internal")
		return
	}
	writeBody(w, r, http.StatusOK, append(body, '\n'))
}

func writeJSONStatus(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeError(w http.ResponseWriter, status int, code string) {
	writeJSONStatus(w, status, map[string]string{"error": code})
}

func writeRetry(w http.ResponseWriter, status int, code string, wait time.Duration) {
	secs := int(math.Ceil(wait.Seconds()))
	if secs < 1 {
		secs = 1
	}
	w.Header().Set("Retry-After", strconv.Itoa(secs))
	writeError(w, status, code)
}
