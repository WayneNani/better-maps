package overlay

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/WayneNani/better-maps/services/db-overlay/internal/guard"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/vendo"
)

// fakeDB answers like the DB endpoints with the recorded fixtures of the vendo package.
type fakeDB struct {
	t        *testing.T
	mu       sync.Mutex
	requests []string // "board 8005556 05:40", "trip", "nearby", "search Siegburg/Bonn"
	boards   map[string]string
	status   int
}

func (f *fakeDB) handler(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(r.Body)
	var req map[string]any
	_ = json.Unmarshal(body, &req)
	file := ""
	var log string
	switch {
	case strings.HasSuffix(r.URL.Path, "/bahnhofstafel/abfahrt"):
		lid, _ := req["ursprungsBahnhofId"].(string)
		eva := ""
		for _, p := range strings.Split(lid, "@") {
			if strings.HasPrefix(p, "L=") {
				eva = p[2:]
			}
		}
		log = "board " + eva + " " + req["anfragezeit"].(string)
		file = f.boards[eva]
	case strings.Contains(r.URL.Path, "/zuglauf/"):
		log = "trip"
		if strings.Contains(r.URL.Path, "#ZE#523#") {
			file = "zuglauf_ice523.json"
		} else {
			file = "zuglauf_ice22.json"
		}
	case strings.HasSuffix(r.URL.Path, "/location/nearby"):
		log, file = "nearby", "nearby_siegburg.json"
	case strings.HasSuffix(r.URL.Path, "/location/search"):
		log, file = "search "+req["searchTerm"].(string), "search_siegburg.json"
	}
	f.mu.Lock()
	f.requests = append(f.requests, log)
	status := f.status
	f.mu.Unlock()
	if status != 0 {
		w.WriteHeader(status)
		w.Write([]byte(`{"status":"ERROR","code":"OPS_BLOCKED"}`))
		return
	}
	if file == "" {
		w.Header().Set("Content-Type", "application/json")
		w.Write([]byte(`{"bahnhofstafelAbfahrtPositionen":[]}`))
		return
	}
	b, err := os.ReadFile("../vendo/testdata/" + file)
	if err != nil {
		f.t.Error(err)
	}
	if strings.HasPrefix(log, "board") {
		b = boardWindow(f.t, b, req["datum"].(string)+"T"+req["anfragezeit"].(string))
	}
	w.Header().Set("Content-Type", "application/json")
	w.Write(b)
}

// boardWindow keeps the departures of the hour from start ("2026-11-26T05:25", Berlin), like DB.
func boardWindow(t *testing.T, b []byte, start string) []byte {
	from, err := time.ParseInLocation("2006-01-02T15:04", start, vendo.Berlin)
	if err != nil {
		t.Fatal(err)
	}
	var board map[string][]map[string]any
	if err := json.Unmarshal(b, &board); err != nil {
		t.Fatal(err)
	}
	var kept []map[string]any
	for _, e := range board["bahnhofstafelAbfahrtPositionen"] {
		planned, _ := time.Parse(time.RFC3339, e["abgangsDatum"].(string))
		if !planned.Before(from) && planned.Before(from.Add(time.Hour)) {
			kept = append(kept, e)
		}
	}
	out, _ := json.Marshal(map[string]any{"bahnhofstafelAbfahrtPositionen": kept})
	return out
}

func (f *fakeDB) log() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.requests...)
}

type clock struct {
	mu sync.Mutex
	t  time.Time
}

func (c *clock) now() time.Time { c.mu.Lock(); defer c.mu.Unlock(); return c.t }

func newService(t *testing.T, now time.Time) (*Service, *fakeDB, *clock) {
	t.Helper()
	db := &fakeDB{t: t, boards: map[string]string{"8005556": "board_siegburg_ice523.json", "8000207": "board_koeln.json"}}
	srv := httptest.NewServer(http.HandlerFunc(db.handler))
	t.Cleanup(srv.Close)
	c, err := vendo.New(vendo.Config{BaseURL: srv.URL, UserAgent: "test"})
	if err != nil {
		t.Fatal(err)
	}
	clk := &clock{t: now}
	return New(c, guard.New(guard.DefaultConfig(), clk.now), DefaultConfig(), clk.now), db, clk
}

func berlin(s string) time.Time {
	t, err := time.ParseInLocation("2006-01-02 15:04", s, vendo.Berlin)
	if err != nil {
		panic(err)
	}
	return t
}

// The case that motivated the service: Transitous had ICE 523 at Siegburg/Bonn at 05:45 (GTFS, no realtime),
// DB at 06:00. The app asks with its stop (DELFI name and coordinates) and its time.
func TestFindTripICE523(t *testing.T) {
	svc, db, _ := newService(t, berlin("2026-11-26 05:00"))
	sq := StationQuery{Name: "Siegburg/Bonn"}.WithCoords(50.7936, 7.2034)
	res, err := svc.FindTrip(context.Background(), sq, TrainQuery{Number: "523", Category: "ICE", Date: "2026-11-26",
		Time: berlin("2026-11-26 05:45")})
	if err != nil {
		t.Fatal(err)
	}
	if res.Trip.Line != "ICE 523" || res.StationStop != 3 || res.Trip.Operator != "DB Fernverkehr AG" {
		t.Fatalf("trip %+v stop %d", res.Trip, res.StationStop)
	}
	stop := res.Trip.Stops[res.StationStop]
	if stop.PlannedDeparture.In(vendo.Berlin).Format("15:04") != "06:00" || stop.Platform != "2" {
		t.Errorf("stop %+v", stop)
	}
	// nearby resolves the station (Siegburg/Bonn, not the bus stop "Bahnhof, Siegburg" 25 m away); the board
	// slot starts 20 min before 05:45.
	if got := strings.Join(db.log(), ","); got != "nearby,board 8005556 05:25,trip" {
		t.Errorf("requests %s", got)
	}

	// Asked again (another device, or the list and the details): everything comes from the caches.
	if _, err := svc.FindTrip(context.Background(), sq, TrainQuery{Number: "523", Date: "2026-11-26",
		Time: berlin("2026-11-26 05:45")}); err != nil {
		t.Fatal(err)
	}
	if n := len(db.log()); n != 3 {
		t.Errorf("%d requests after the second query", n)
	}
}

func TestFindTripChecksNumberDateAndTime(t *testing.T) {
	svc, _, _ := newService(t, berlin("2026-11-26 05:00"))
	sq := StationQuery{EVA: "8005556"}
	for name, tq := range map[string]TrainQuery{
		"other number": {Number: "525", Time: berlin("2026-11-26 05:45")},
		"other day":    {Number: "523", Date: "2026-11-28", Time: berlin("2026-11-26 05:45")},
		"too far off":  {Number: "523", Time: berlin("2026-11-26 03:59")},
	} {
		if _, err := svc.FindTrip(context.Background(), sq, tq); !errors.Is(err, ErrNotFound) {
			t.Errorf("%s: %v", name, err)
		}
	}
	for name, tq := range map[string]TrainQuery{
		"no number":   {Time: berlin("2026-11-26 05:45")},
		"letters":     {Number: "RE5", Time: berlin("2026-11-26 05:45")},
		"no time":     {Number: "523"},
		"far ahead":   {Number: "523", Time: berlin("2026-12-26 05:45")},
		"in the past": {Number: "523", Time: berlin("2026-11-24 05:45")},
	} {
		var inv *ErrInvalid
		if _, err := svc.FindTrip(context.Background(), sq, tq); !errors.As(err, &inv) {
			t.Errorf("%s: %v", name, err)
		}
	}
}

func TestFindTripFallsBackToNextHour(t *testing.T) {
	svc, db, _ := newService(t, berlin("2026-11-26 05:00"))
	// 04:50 + 90 min tolerance reaches 06:00, but the first board slot (04:30) ends at 05:30.
	res, err := svc.FindTrip(context.Background(), StationQuery{EVA: "8005556"},
		TrainQuery{Number: "523", Time: berlin("2026-11-26 04:50")})
	if err != nil {
		t.Fatal(err)
	}
	if res.Trip.Number != "523" {
		t.Errorf("trip %+v", res.Trip)
	}
	if got := strings.Join(db.log(), ","); got != "search 8005556,board 8005556 04:30,board 8005556 05:30,trip" {
		t.Errorf("requests %s", got)
	}
}

func TestDepartures(t *testing.T) {
	svc, db, _ := newService(t, berlin("2026-12-03 23:40"))
	st, deps, err := svc.Departures(context.Background(), StationQuery{EVA: "8000207"}, berlin("2026-12-03 23:44"),
		20*time.Minute)
	if err != nil {
		t.Fatal(err)
	}
	if st.EVA != "8000207" {
		t.Errorf("station %+v", st)
	}
	// 23:44 .. 00:04: the S19 planned 23:41 leaves at 23:44 (late), ICE 22 at 00:14 is outside.
	var lines []string
	for _, d := range deps {
		lines = append(lines, d.Line)
	}
	if got := strings.Join(lines, ","); got != "S19,S11,Bus RE6,RE1,STR 16,Bus 132" {
		t.Errorf("departures %s", got)
	}
	if got := strings.Join(db.log(), ","); got != "search 8000207,board 8000207 23:40" {
		t.Errorf("requests %s", got)
	}
	for _, bad := range []time.Duration{0, 61 * time.Minute} {
		if _, _, err := svc.Departures(context.Background(), StationQuery{EVA: "8000207"}, berlin("2026-12-03 23:44"), bad); err == nil {
			t.Errorf("duration %v accepted", bad)
		}
	}
}

func TestStationValidation(t *testing.T) {
	svc, db, _ := newService(t, berlin("2026-12-03 23:40"))
	for _, q := range []StationQuery{{}, {EVA: "12ab"}, {EVA: "1234567890"}, {Name: strings.Repeat("x", 101)},
		StationQuery{}.WithCoords(10, 7), StationQuery{}.WithCoords(50, 120)} {
		var inv *ErrInvalid
		if _, err := svc.Station(context.Background(), q); !errors.As(err, &inv) {
			t.Errorf("%+v: %v", q, err)
		}
	}
	if len(db.log()) != 0 {
		t.Error("requests for invalid queries")
	}
}

func TestStationByNameOnly(t *testing.T) {
	svc, db, _ := newService(t, berlin("2026-12-03 23:40"))
	st, err := svc.Station(context.Background(), StationQuery{Name: "Siegburg/Bonn"})
	if err != nil || st.EVA != "8005556" {
		t.Fatalf("%+v %v", st, err)
	}
	if _, err := svc.Station(context.Background(), StationQuery{Name: "Wuppertal Hbf"}); !errors.Is(err, ErrNotFound) {
		t.Errorf("unrelated name: %v", err)
	}
	if got := strings.Join(db.log(), ","); got != "search Siegburg/Bonn,search Wuppertal Hbf" {
		t.Errorf("requests %s", got)
	}
}

func TestBlockedUpstreamPauses(t *testing.T) {
	svc, db, _ := newService(t, berlin("2026-11-26 05:00"))
	db.status = 452
	sq := StationQuery{EVA: "8005556"}
	tq := TrainQuery{Number: "523", Time: berlin("2026-11-26 05:45")}
	if _, err := svc.FindTrip(context.Background(), sq, tq); !errors.Is(err, vendo.ErrBlocked) {
		t.Fatalf("first: %v", err)
	}
	var paused *guard.PausedError
	if _, err := svc.FindTrip(context.Background(), sq, tq); !errors.As(err, &paused) {
		t.Fatalf("second: %v", err)
	}
	if n := len(db.log()); n != 1 {
		t.Errorf("%d requests while paused", n)
	}
}

func TestMatchBoardAcrossMidnight(t *testing.T) {
	// A night train that started on the 3rd, at the station at 00:14 on the 4th. Transitous names the service
	// day of the trip start; DB's trip id the day of the start, too, or the next day for trains whose GTFS
	// times are after 24:00.
	entries := []vendo.BoardEntry{
		{Number: "22", Category: "ICE", Date: "2026-12-03", PlannedTime: berlin("2026-12-04 00:14"), TripID: "a"},
		{Number: "22", Category: "ICE", Date: "2026-12-04", PlannedTime: berlin("2026-12-05 00:14"), TripID: "b"},
	}
	for _, date := range []string{"2026-12-03", "2026-12-04", ""} {
		e, ok := matchBoard(entries, TrainQuery{Number: "022", Date: date, Time: berlin("2026-12-04 00:10")})
		if !ok || e.TripID != "a" {
			t.Errorf("date %q: %v %v", date, e.TripID, ok)
		}
	}
	if _, ok := matchBoard(entries, TrainQuery{Number: "22", Date: "2026-12-01", Time: berlin("2026-12-04 00:10")}); ok {
		t.Error("matched a train three days off")
	}
}

func TestMatchBoardPrefersCategoryAndTime(t *testing.T) {
	entries := []vendo.BoardEntry{
		{Number: "100", Category: "Bus", PlannedTime: berlin("2026-12-04 10:00"), TripID: "bus"},
		{Number: "100", Category: "RE", PlannedTime: berlin("2026-12-04 10:10"), TripID: "re"},
		{Number: "100", Category: "RE", PlannedTime: berlin("2026-12-04 11:20"), TripID: "late"},
	}
	if e, _ := matchBoard(entries, TrainQuery{Number: "100", Category: "RE", Time: berlin("2026-12-04 10:00")}); e.TripID != "re" {
		t.Errorf("got %s", e.TripID)
	}
	if e, _ := matchBoard(entries, TrainQuery{Number: "100", Time: berlin("2026-12-04 10:00")}); e.TripID != "bus" {
		t.Errorf("without category got %s", e.TripID)
	}
}

func TestNameSimilarity(t *testing.T) {
	for _, c := range []struct {
		a, b string
		min  float64
		max  float64
	}{
		{"Frankfurt (Main) Hauptbahnhof", "Frankfurt(Main)Hbf", 1, 1},
		{"Köln Hbf", "Koeln Hauptbahnhof", 1, 1},
		{"Siegburg/Bonn", "Siegburg/Bonn", 1, 1},
		{"Bonn Hbf", "Hauptbahnhof, Bonn", 1, 1},
		{"Frankfurt(M) Flughafen Fernbf", "Frankfurt (Main) Flughafen Fernbahnhof", 0.3, 0.8},
		{"Düsseldorf Hbf", "Duisburg Hbf", 0, 0.34},
		{"", "x", 0, 0},
	} {
		got := nameSimilarity(c.a, c.b)
		// Token order matters for the joined comparison; "Bonn Hbf" vs "Hauptbahnhof, Bonn" share all tokens.
		if got < c.min || got > c.max {
			t.Errorf("%q ~ %q = %.2f, want %.2f..%.2f", c.a, c.b, got, c.min, c.max)
		}
	}
}

func TestBestStationRejectsFarAway(t *testing.T) {
	q := StationQuery{Name: "Siegburg/Bonn"}.WithCoords(51.0, 7.0)
	if _, ok := bestStation(q, []vendo.Location{{EVA: "8005556", Name: "Siegburg/Bonn", Lat: 50.794, Lon: 7.2026}}); ok {
		t.Error("accepted a station 27 km away")
	}
}
