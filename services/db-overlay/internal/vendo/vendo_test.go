package vendo

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"regexp"
	"strings"
	"testing"
	"time"
)

const testUA = "better-maps-db-overlay/test (unofficial client)"

func fixture(t *testing.T, name string) []byte {
	t.Helper()
	b, err := os.ReadFile("testdata/" + name)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

type recorded struct {
	method, path, accept, contentType, lang, ua, correlation string
	body                                                     map[string]any
}

// fakeDB serves fixtures and records the last request.
func fakeDB(t *testing.T, status int, contentType string, body []byte) (*Client, *recorded) {
	t.Helper()
	rec := &recorded{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		rec.method, rec.path = r.Method, r.URL.EscapedPath()
		rec.accept, rec.contentType = r.Header.Get("Accept"), r.Header.Get("Content-Type")
		rec.lang, rec.ua, rec.correlation = r.Header.Get("Accept-Language"), r.Header.Get("User-Agent"), r.Header.Get("X-Correlation-ID")
		rec.body = nil
		if b, _ := io.ReadAll(r.Body); len(b) > 0 {
			_ = json.Unmarshal(b, &rec.body)
		}
		w.Header().Set("Content-Type", contentType)
		w.WriteHeader(status)
		w.Write(body)
	}))
	t.Cleanup(srv.Close)
	c, err := New(Config{BaseURL: srv.URL + "/mob", UserAgent: testUA, Timeout: 5 * time.Second})
	if err != nil {
		t.Fatal(err)
	}
	return c, rec
}

var reCorrelation = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}_[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$`)

func TestBoardRequestAndParse(t *testing.T) {
	c, rec := fakeDB(t, 200, typeBoard, fixture(t, "board_koeln.json"))
	when := time.Date(2026, 12, 3, 22, 44, 30, 0, time.UTC) // 23:44 in Berlin
	entries, err := c.Board(context.Background(), "A=1@O=Köln Hbf@L=8000207@", when)
	if err != nil {
		t.Fatal(err)
	}
	if rec.method != "POST" || rec.path != "/mob/bahnhofstafel/abfahrt" {
		t.Errorf("request %s %s", rec.method, rec.path)
	}
	if rec.accept != typeBoard || rec.contentType != typeBoard || rec.ua != testUA || rec.lang != "en,de" {
		t.Errorf("headers accept=%q ct=%q ua=%q lang=%q", rec.accept, rec.contentType, rec.ua, rec.lang)
	}
	if !reCorrelation.MatchString(rec.correlation) {
		t.Errorf("correlation id %q", rec.correlation)
	}
	if rec.body["anfragezeit"] != "23:44" || rec.body["datum"] != "2026-12-03" ||
		rec.body["ursprungsBahnhofId"] != "A=1@O=Köln Hbf@L=8000207@" {
		t.Errorf("body %v", rec.body)
	}
	if len(entries) != 13 {
		t.Fatalf("%d entries", len(entries))
	}
	var ice *BoardEntry
	for i := range entries {
		if entries[i].Line == "ICE 22" {
			ice = &entries[i]
		}
	}
	if ice == nil {
		t.Fatal("ICE 22 missing")
	}
	if ice.Number != "22" || ice.Category != "ICE" || ice.Direction != "Dortmund Hbf" || ice.Date != "2026-12-03" ||
		ice.Stop.EVA != "8000207" || ice.PlannedPlatform != "2 A-C" || ice.Platform != "" || ice.Cancelled {
		t.Errorf("ICE 22: %+v", *ice)
	}
	if want := time.Date(2026, 12, 4, 0, 14, 0, 0, Berlin); !ice.PlannedTime.Equal(want) || ice.Time == nil || !ice.Time.Equal(want) {
		t.Errorf("ICE 22 times %v %v", ice.PlannedTime, ice.Time)
	}
	// The S19 number is in "zugnummer", the trip id has the line ("ZE#S19").
	if entries[0].Line != "S19" || entries[0].Number != "32048" || entries[0].Time == nil {
		t.Errorf("first entry %+v", entries[0])
	}
}

func TestBoardSynthetic523(t *testing.T) {
	c, _ := fakeDB(t, 200, typeBoard+"; charset=UTF-8", fixture(t, "board_siegburg_ice523.json"))
	entries, err := c.Board(context.Background(), "A=1@L=8005556@", time.Now())
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != 3 {
		t.Fatalf("%d entries", len(entries))
	}
	bus, s19, ice := entries[0], entries[1], entries[2]
	if bus.Line != "Bus SEV" || bus.Stop.EVA != "8089999" {
		t.Errorf("bus %+v", bus)
	}
	if !s19.Cancelled || s19.Time != nil {
		t.Errorf("S19 should be cancelled: %+v", s19)
	}
	if ice.Number != "523" || ice.Date != "2026-11-26" || ice.PlannedPlatform != "1" || ice.Platform != "2" ||
		ice.Cancelled || len(ice.Remarks) != 1 {
		t.Errorf("ICE 523 %+v", ice)
	}
	if ice.PlannedTime.In(Berlin).Format("15:04") != "06:00" || ice.Time.In(Berlin).Format("15:04") != "06:02" {
		t.Errorf("ICE 523 times %v %v", ice.PlannedTime, ice.Time)
	}
}

func TestTripRequestAndParse(t *testing.T) {
	c, rec := fakeDB(t, 200, typeTrip, fixture(t, "zuglauf_ice22.json"))
	id := "2|#VN#1#ST#1796235237#PI#0#ZI#144488#TA#0#DA#31226#1S#8000105#1T#2142#LS#8000080#LT#10128#PU#80#RT#1#CA#ICE#ZE#22#ZB#ICE            22#PC#0#FR#8000105#FT#2142#TO#8000080#TT#10128#"
	trip, err := c.Trip(context.Background(), id)
	if err != nil {
		t.Fatal(err)
	}
	if rec.method != "GET" || !strings.HasPrefix(rec.path, "/mob/zuglauf/2%7C%23VN%231%23ST%23") || rec.accept != typeTrip {
		t.Errorf("request %s %s %s", rec.method, rec.path, rec.accept)
	}
	if trip.Line != "ICE 22" || trip.Number != "22" || trip.Operator != "DB Fernverkehr AG" || trip.Date != "2026-12-03" ||
		trip.Direction != "Dortmund Hbf" || trip.Cancelled || len(trip.Stops) != 8 {
		t.Fatalf("trip %+v", trip)
	}
	fra := trip.Stops[0]
	if fra.Station.EVA != "8000105" || fra.PlannedArrival != nil || fra.PlannedDeparture == nil ||
		fra.PlannedPlatform != "6" || fra.Platform != "11" || fra.Station.Lat < 50 || fra.Station.Lon < 8 {
		t.Errorf("Frankfurt %+v", fra)
	}
	bonn := trip.Stops[4]
	if bonn.Station.Name != "Bonn Hbf" || bonn.Departure.Sub(*bonn.PlannedDeparture) != 3*time.Minute {
		t.Errorf("Bonn %+v", bonn)
	}
	last := trip.Stops[7]
	if last.PlannedDeparture != nil || last.PlannedArrival == nil {
		t.Errorf("Dortmund %+v", last)
	}
}

func TestTripSynthetic523(t *testing.T) {
	c, _ := fakeDB(t, 200, typeTrip, fixture(t, "zuglauf_ice523.json"))
	trip, err := c.Trip(context.Background(), "2|#VN#1#DA#261126#ZE#523#")
	if err != nil {
		t.Fatal(err)
	}
	if trip.Cancelled || !trip.Stops[2].Cancelled || trip.Stops[3].Cancelled || len(trip.Remarks) != 1 ||
		!strings.HasPrefix(trip.Remarks[0], "Bauarbeiten Wegen") {
		t.Errorf("trip %+v", trip)
	}
}

func TestTripRejectsInvalidID(t *testing.T) {
	c, rec := fakeDB(t, 200, typeTrip, fixture(t, "zuglauf_ice22.json"))
	for _, id := range []string{"", "abc", "2|#VN\n#1", strings.Repeat("2|#", 300)} {
		if _, err := c.Trip(context.Background(), id); err == nil {
			t.Errorf("accepted %q", id)
		}
	}
	if rec.method != "" {
		t.Error("request sent for an invalid id")
	}
}

func TestLocations(t *testing.T) {
	c, rec := fakeDB(t, 200, typeLocation, fixture(t, "nearby_siegburg.json"))
	locs, err := c.Nearby(context.Background(), 50.7936, 7.2034, 800, 8, RailProducts)
	if err != nil {
		t.Fatal(err)
	}
	area := rec.body["area"].(map[string]any)
	if rec.path != "/mob/location/nearby" || area["radius"].(float64) != 800 || len(rec.body["products"].([]any)) != 5 {
		t.Errorf("request %s %v", rec.path, rec.body)
	}
	if len(locs) != 3 || locs[1].EVA != "8005556" || locs[1].Name != "Siegburg/Bonn" || locs[1].Distance != 74 ||
		locs[1].ID == "" || len(locs[1].Products) != 4 {
		t.Errorf("nearby %+v", locs)
	}

	c, rec = fakeDB(t, 200, typeLocation, fixture(t, "search_siegburg.json"))
	locs, err = c.Search(context.Background(), "Siegburg/Bonn", 5)
	if err != nil {
		t.Fatal(err)
	}
	if rec.path != "/mob/location/search" || rec.body["searchTerm"] != "Siegburg/Bonn" {
		t.Errorf("request %s %v", rec.path, rec.body)
	}
	if len(locs) != 3 || locs[0].EVA != "8005556" || locs[0].Lat != 50.794052 {
		t.Errorf("search %+v", locs)
	}
}

func TestErrors(t *testing.T) {
	cases := []struct {
		name   string
		status int
		ct     string
		body   []byte
		check  func(error) bool
	}{
		{"ops blocked", 452, "application/json", fixture(t, "ops_blocked.json"), func(e error) bool { return errors.Is(e, ErrBlocked) }},
		{"access denied", 403, "text/html", []byte("<HTML><TITLE>Access Denied</TITLE></HTML>"), func(e error) bool { return errors.Is(e, ErrBlocked) }},
		{"rate limited", 429, "application/json", []byte("{}"), func(e error) bool {
			var r *RateLimitedError
			return errors.As(e, &r) && r.RetryAfter == 30*time.Second
		}},
		{"fatal", 500, typeBoard, fixture(t, "fatal.json"), func(e error) bool {
			var s *StatusError
			return errors.As(e, &s) && s.Status == 500 && s.Code == "FATAL" && !s.Temporary()
		}},
		{"bad gateway", 502, "text/html", []byte("<html>"), func(e error) bool {
			var s *StatusError
			return errors.As(e, &s) && s.Temporary()
		}},
		{"not json", 200, "text/html", []byte("<html>"), func(e error) bool { return errors.Is(e, ErrBadResponse) }},
		{"broken json", 200, typeBoard, []byte(`{"bahnhofstafelAbfahrtPositionen": [`), func(e error) bool { return errors.Is(e, ErrBadResponse) }},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			rec := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				w.Header().Set("Content-Type", tc.ct)
				w.Header().Set("Retry-After", "30")
				w.WriteHeader(tc.status)
				w.Write(tc.body)
			}))
			defer rec.Close()
			c, _ := New(Config{BaseURL: rec.URL, UserAgent: testUA})
			_, err := c.Board(context.Background(), "A=1@L=1@", time.Now())
			if err == nil || !tc.check(err) {
				t.Errorf("error %v", err)
			}
		})
	}
}

func TestNewValidates(t *testing.T) {
	if _, err := New(Config{UserAgent: " "}); err == nil {
		t.Error("empty User-Agent accepted")
	}
	if _, err := New(Config{UserAgent: "x", BaseURL: "ftp://x"}); err == nil {
		t.Error("ftp accepted")
	}
	c, err := New(Config{UserAgent: "x"})
	if err != nil || c.base != DefaultBaseURL {
		t.Errorf("default base %v %v", c, err)
	}
}

func TestTripIDDate(t *testing.T) {
	for id, want := range map[string]string{
		"2|#VN#1#DA#31226#ZE#22#":  "2026-12-03",
		"2|#VN#1#DA#291224#ZE#1#":  "2024-12-29",
		"2|#VN#1#DA#311126#ZE#1#":  "", // 31 Nov does not exist
		"2|#VN#1#DA#1326#ZE#1#":    "", // too short
		"2|#VN#1#ZE#1#":            "",
		"2|#VN#1#DA#x1226#ZE#1#":   "",
		"2|#VN#1#DA#11226#ZE#523#": "2026-12-01",
	} {
		if got := TripIDDate(id); got != want {
			t.Errorf("%s: %q, want %q", id, got, want)
		}
	}
}

func TestTrainNumber(t *testing.T) {
	for in, want := range map[[2]string]string{
		{"523", ""}: "523", {"", "026841"}: "26841", {"S19", "32048"}: "32048", {"", ""}: "", {"000", ""}: "0", {"RE 5", "x"}: "",
	} {
		if got := trainNumber(in[0], in[1]); got != want {
			t.Errorf("%v: %q, want %q", in, got, want)
		}
	}
}

func TestCancelNotes(t *testing.T) {
	for text, want := range map[string]bool{
		"Halt entfällt": true, "Stop cancelled": true, "Fahrt fällt aus": true, "Zug fällt heute aus": true,
		"ICE 523 fällt aus": true, "Bordbistro fällt aus": false, "Abweichende Abfahrtszeit": false,
		"Zusätzlicher Halt": false, "": false,
	} {
		if got := isCancelNote(rawNote{Text: flexString(text)}); got != want {
			t.Errorf("%q: %v", text, got)
		}
	}
	if !isCancelNote(rawNote{Key: "text.realtime.stop.cancelled"}) || !isCancelNote(rawNote{Type: "HALT_AUSFALL"}) {
		t.Error("keys")
	}
}

func TestFlexTypes(t *testing.T) {
	var v struct {
		A flexString `json:"a"`
		B flexString `json:"b"`
		C flexString `json:"c"`
		D flexBool   `json:"d"`
		E flexBool   `json:"e"`
	}
	if err := json.Unmarshal([]byte(`{"a":"x","b":523,"c":null,"d":true,"e":"yes"}`), &v); err != nil {
		t.Fatal(err)
	}
	if v.A != "x" || v.B != "523" || v.C != "" || !v.D || v.E {
		t.Errorf("%+v", v)
	}
}

func TestLocationField(t *testing.T) {
	id := "A=1@O=Siegburg/Bonn@X=7203029@Y=50793916@U=80@L=8005556@"
	l := rawLocation{LocationID: flexString(id)}.parse()
	if l.EVA != "8005556" || l.Name != "Siegburg/Bonn" || l.Lat != 50.793916 || l.Lon != 7.203029 {
		t.Errorf("%+v", l)
	}
}
