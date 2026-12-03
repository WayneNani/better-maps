// Package overlay answers the app's questions with DB data: the departures of a station, and the run of a train
// identified by number, day and its time at a station. Stations given as name and coordinates (DELFI stops of
// Transitous) are resolved to DB stations. All DB requests go through a guard (rate limit, pauses) and caches.
package overlay

import (
	"context"
	"errors"
	"fmt"
	"math"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/WayneNani/better-maps/services/db-overlay/internal/cache"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/guard"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/vendo"
)

// Upstream is the DB client (vendo.Client, a fake in tests).
type Upstream interface {
	Board(ctx context.Context, locationID string, when time.Time) ([]vendo.BoardEntry, error)
	Trip(ctx context.Context, id string) (*vendo.Trip, error)
	Search(ctx context.Context, term string, max int) ([]vendo.Location, error)
	Nearby(ctx context.Context, lat, lon float64, radius, max int, products []string) ([]vendo.Location, error)
}

// ErrNotFound means DB does not know the station or train.
var ErrNotFound = errors.New("not found")

// ErrInvalid means the query is incomplete or out of range.
type ErrInvalid struct{ Msg string }

func (e *ErrInvalid) Error() string { return "invalid query: " + e.Msg }

// Config holds cache lifetimes.
type Config struct {
	BoardTTL   time.Duration // realtime boards
	TripTTL    time.Duration // realtime train runs
	StationTTL time.Duration // resolved stations
	MissTTL    time.Duration // "no DB station here"
	MaxEntries int           // per cache
}

// DefaultConfig returns the production settings.
func DefaultConfig() Config {
	return Config{BoardTTL: 45 * time.Second, TripTTL: 45 * time.Second, StationTTL: 7 * 24 * time.Hour,
		MissTTL: time.Hour, MaxEntries: 5000}
}

// Service is safe for concurrent use.
type Service struct {
	up       Upstream
	guard    *guard.Guard
	cfg      Config
	now      func() time.Time
	boards   *cache.Cache[[]vendo.BoardEntry]
	trips    *cache.Cache[*vendo.Trip]
	stations *cache.Cache[stationResult]
}

type stationResult struct {
	loc   vendo.Location
	found bool
}

// New returns a service. now may be nil (time.Now).
func New(up Upstream, g *guard.Guard, cfg Config, now func() time.Time) *Service {
	if now == nil {
		now = time.Now
	}
	const loadTimeout = 25 * time.Second
	return &Service{up: up, guard: g, cfg: cfg, now: now,
		boards:   cache.New[[]vendo.BoardEntry](cfg.MaxEntries, loadTimeout, now),
		trips:    cache.New[*vendo.Trip](cfg.MaxEntries, loadTimeout, now),
		stations: cache.New[stationResult](cfg.MaxEntries, loadTimeout, now)}
}

// Guard returns the guard (for the status endpoint).
func (s *Service) Guard() *guard.Guard { return s.guard }

// CacheStats returns entries, hits and misses per cache.
func (s *Service) CacheStats() map[string][3]uint64 {
	out := map[string][3]uint64{}
	for name, f := range map[string]func() (int, uint64, uint64){
		"boards": s.boards.Stats, "trips": s.trips.Stats, "stations": s.stations.Stats} {
		n, h, m := f()
		out[name] = [3]uint64{uint64(n), h, m}
	}
	return out
}

// StationQuery is a DB station number, or a stop by name and/or coordinates.
type StationQuery struct {
	EVA      string
	Name     string
	Lat, Lon float64
	hasLL    bool
}

// HasCoords reports whether coordinates were given.
func (q StationQuery) HasCoords() bool { return q.hasLL }

// WithCoords sets the coordinates.
func (q StationQuery) WithCoords(lat, lon float64) StationQuery {
	q.Lat, q.Lon, q.hasLL = lat, lon, true
	return q
}

var reEVA = regexp.MustCompile(`^[0-9]{6,9}$`)

// Validate checks the query.
func (q StationQuery) Validate() error {
	switch {
	case q.EVA != "" && !reEVA.MatchString(q.EVA):
		return &ErrInvalid{"eva must be 6 to 9 digits"}
	case len(q.Name) > 100:
		return &ErrInvalid{"name too long"}
	case q.hasLL && (math.IsNaN(q.Lat) || math.IsNaN(q.Lon) || q.Lat < 34 || q.Lat > 72 || q.Lon < -26 || q.Lon > 46):
		return &ErrInvalid{"coordinates outside Europe"}
	case q.EVA == "" && strings.TrimSpace(q.Name) == "" && !q.hasLL:
		return &ErrInvalid{"eva, name or lat/lon required"}
	}
	return nil
}

// up* run one guarded request.
func (s *Service) upBoard(ctx context.Context, lid string, when time.Time) (out []vendo.BoardEntry, err error) {
	err = s.guard.Do(ctx, func(ctx context.Context) error { out, err = s.up.Board(ctx, lid, when); return err })
	return out, err
}

func (s *Service) upTrip(ctx context.Context, id string) (out *vendo.Trip, err error) {
	err = s.guard.Do(ctx, func(ctx context.Context) error { out, err = s.up.Trip(ctx, id); return err })
	return out, err
}

func (s *Service) upSearch(ctx context.Context, term string) (out []vendo.Location, err error) {
	err = s.guard.Do(ctx, func(ctx context.Context) error { out, err = s.up.Search(ctx, term, 8); return err })
	return out, err
}

func (s *Service) upNearby(ctx context.Context, lat, lon float64) (out []vendo.Location, err error) {
	err = s.guard.Do(ctx, func(ctx context.Context) error {
		out, err = s.up.Nearby(ctx, lat, lon, int(maxStationDistance), 10, vendo.RailProducts)
		return err
	})
	return out, err
}

// Station resolves the query to a DB station. A DB number is taken as it is (no request).
func (s *Service) Station(ctx context.Context, q StationQuery) (vendo.Location, error) {
	if err := q.Validate(); err != nil {
		return vendo.Location{}, err
	}
	if q.EVA != "" {
		return s.stationByEVA(ctx, q.EVA)
	}
	key := strings.Join(normalizeName(q.Name), " ")
	if q.hasLL {
		// About 100 m: neighbouring platforms of one stop share the entry.
		key += fmt.Sprintf("|%.3f,%.3f", q.Lat, q.Lon)
	}
	res, _, err := s.stations.Load(ctx, key, func(ctx context.Context) (stationResult, time.Duration, error) {
		var candidates []vendo.Location
		if q.hasLL {
			near, err := s.upNearby(ctx, q.Lat, q.Lon)
			if err != nil {
				return stationResult{}, 0, err
			}
			candidates = near
			if best, ok := bestStation(q, near); ok && (q.Name == "" || nameSimilarity(q.Name, best.Name) >= 0.5) {
				return stationResult{best, true}, s.cfg.StationTTL, nil
			}
		}
		if strings.TrimSpace(q.Name) != "" {
			found, err := s.upSearch(ctx, q.Name)
			if err != nil {
				return stationResult{}, 0, err
			}
			candidates = append(candidates, found...)
		}
		if best, ok := bestStation(q, candidates); ok {
			return stationResult{best, true}, s.cfg.StationTTL, nil
		}
		return stationResult{}, s.cfg.MissTTL, nil
	})
	if err != nil {
		return vendo.Location{}, err
	}
	if !res.found {
		return vendo.Location{}, ErrNotFound
	}
	return res.loc, nil
}

// stationByEVA looks the number up once (the board wants DB's full location id with name and coordinates); if the
// search does not list it, a minimal id is used.
func (s *Service) stationByEVA(ctx context.Context, eva string) (vendo.Location, error) {
	res, _, err := s.stations.Load(ctx, "eva|"+eva, func(ctx context.Context) (stationResult, time.Duration, error) {
		found, err := s.upSearch(ctx, eva)
		if err != nil {
			return stationResult{}, 0, err
		}
		for _, l := range found {
			if l.EVA == eva && l.ID != "" {
				return stationResult{l, true}, s.cfg.StationTTL, nil
			}
		}
		return stationResult{vendo.Location{EVA: eva, ID: "A=1@L=" + eva + "@"}, true}, s.cfg.StationTTL, nil
	})
	return res.loc, err
}

// board returns the board of a station starting at the 5-minute slot of when (cached per slot).
func (s *Service) board(ctx context.Context, st vendo.Location, when time.Time) ([]vendo.BoardEntry, error) {
	slot := when.In(vendo.Berlin).Truncate(5 * time.Minute)
	key := st.EVA + "|" + strconv.FormatInt(slot.Unix(), 10)
	entries, _, err := s.boards.Load(ctx, key, func(ctx context.Context) ([]vendo.BoardEntry, time.Duration, error) {
		e, err := s.upBoard(ctx, st.ID, slot)
		return e, s.cfg.BoardTTL, err
	})
	return entries, err
}

// MaxDuration is the longest departure window (one board of DB covers an hour).
const MaxDuration = 60 * time.Minute

// Departures returns the departures of the station from when on, for duration (at most MaxDuration).
func (s *Service) Departures(ctx context.Context, q StationQuery, when time.Time, duration time.Duration) (vendo.Location, []vendo.BoardEntry, error) {
	if duration <= 0 || duration > MaxDuration {
		return vendo.Location{}, nil, &ErrInvalid{"duration must be 1 to 60 minutes"}
	}
	if d := when.Sub(s.now()); d > 7*24*time.Hour || d < -12*time.Hour {
		return vendo.Location{}, nil, &ErrInvalid{"when must be within 12 hours ago and 7 days ahead"}
	}
	st, err := s.Station(ctx, q)
	if err != nil {
		return vendo.Location{}, nil, err
	}
	entries, err := s.board(ctx, st, when)
	if err != nil {
		return st, nil, err
	}
	end := when.Add(duration)
	out := []vendo.BoardEntry{}
	for _, e := range entries {
		t := e.PlannedTime
		if e.Time != nil {
			t = *e.Time
		}
		// Late trains planned before when are still to come.
		if t.Before(when.Truncate(time.Minute)) || !e.PlannedTime.Before(end) {
			continue
		}
		out = append(out, e)
	}
	return st, out, nil
}

// TripResult is a train run and the index of the queried station in its stops (-1 if not found).
type TripResult struct {
	Trip        *vendo.Trip
	StationStop int
}

// Trip returns the run of a train by DB trip id.
func (s *Service) TripByID(ctx context.Context, id string) (*vendo.Trip, error) {
	if !vendo.ValidTripID(id) {
		return nil, &ErrInvalid{"invalid trip id"}
	}
	trip, _, err := s.trips.Load(ctx, id, func(ctx context.Context) (*vendo.Trip, time.Duration, error) {
		t, err := s.upTrip(ctx, id)
		return t, s.cfg.TripTTL, err
	})
	return trip, err
}

// FindTrip finds a train by number at a station and returns its run. The board is searched around the given time
// (DB's planned time may differ from the caller's), then in the following hour.
func (s *Service) FindTrip(ctx context.Context, sq StationQuery, tq TrainQuery) (TripResult, error) {
	if normalizeNumber(tq.Number) == "" {
		return TripResult{}, &ErrInvalid{"number must be digits"}
	}
	if tq.Time.IsZero() {
		return TripResult{}, &ErrInvalid{"time required"}
	}
	if d := tq.Time.Sub(s.now()); d > 7*24*time.Hour || d < -24*time.Hour {
		return TripResult{}, &ErrInvalid{"time must be within a day ago and 7 days ahead"}
	}
	st, err := s.Station(ctx, sq)
	if err != nil {
		return TripResult{}, err
	}
	// A board slot 20 to 25 minutes before the time covers [-20 min, +35 min]; the next hour is the fallback.
	first := tq.Time.Add(-20 * time.Minute)
	var entry vendo.BoardEntry
	found := false
	for _, start := range []time.Time{first, first.In(vendo.Berlin).Truncate(5 * time.Minute).Add(time.Hour)} {
		entries, err := s.board(ctx, st, start)
		if err != nil {
			return TripResult{}, err
		}
		if entry, found = matchBoard(entries, tq); found {
			break
		}
	}
	if !found {
		return TripResult{}, ErrNotFound
	}
	trip, err := s.TripByID(ctx, entry.TripID)
	if err != nil {
		return TripResult{}, err
	}
	idx := -1
	for i, stop := range trip.Stops {
		if stop.Station.EVA == entry.Stop.EVA || stop.Station.EVA == st.EVA {
			idx = i
			break
		}
	}
	return TripResult{Trip: trip, StationStop: idx}, nil
}
