package overlay

import (
	"math"
	"sort"
	"strings"
	"time"
	"unicode"

	"github.com/WayneNani/better-maps/services/db-overlay/internal/vendo"
)

// normalizeName makes station names of DELFI (GTFS) and DB comparable: "Frankfurt (Main) Hauptbahnhof" and
// "Frankfurt(Main)Hbf" both become the tokens "frankfurt main hbf".
func normalizeName(s string) []string {
	s = strings.ToLower(s)
	r := strings.NewReplacer("ä", "ae", "ö", "oe", "ü", "ue", "ß", "ss", "é", "e", "è", "e")
	s = r.Replace(s)
	var b strings.Builder
	for _, c := range s {
		if unicode.IsLetter(c) || unicode.IsDigit(c) {
			b.WriteRune(c)
		} else {
			b.WriteRune(' ')
		}
	}
	var tokens []string
	for _, t := range strings.Fields(b.String()) {
		switch t {
		case "hauptbahnhof":
			t = "hbf"
		case "bahnhof", "bhf":
			t = "bf"
		case "st", "sankt":
			t = "st"
		}
		tokens = append(tokens, t)
	}
	return tokens
}

// nameSimilarity is 1 for equal names, high if one contains the other, else the share of common tokens.
func nameSimilarity(a, b string) float64 {
	ta, tb := normalizeName(a), normalizeName(b)
	if len(ta) == 0 || len(tb) == 0 {
		return 0
	}
	ja, jb := strings.Join(ta, ""), strings.Join(tb, "")
	if ja == jb {
		return 1
	}
	if strings.Contains(ja, jb) || strings.Contains(jb, ja) {
		return 0.8
	}
	set := map[string]bool{}
	for _, t := range ta {
		set[t] = true
	}
	common := 0
	union := len(set)
	seen := map[string]bool{}
	for _, t := range tb {
		if seen[t] {
			continue
		}
		seen[t] = true
		if set[t] {
			common++
		} else {
			union++
		}
	}
	return float64(common) / float64(union)
}

// distanceMeters is the great-circle distance.
func distanceMeters(lat1, lon1, lat2, lon2 float64) float64 {
	const r = 6371000
	p1, p2 := lat1*math.Pi/180, lat2*math.Pi/180
	dp, dl := (lat2-lat1)*math.Pi/180, (lon2-lon1)*math.Pi/180
	a := math.Sin(dp/2)*math.Sin(dp/2) + math.Cos(p1)*math.Cos(p2)*math.Sin(dl/2)*math.Sin(dl/2)
	return 2 * r * math.Atan2(math.Sqrt(a), math.Sqrt(1-a))
}

var railProducts = map[string]bool{}

func init() {
	for _, p := range vendo.RailProducts {
		railProducts[p] = true
	}
}

// stationScore rates a DB station as the match of a stop given by name and/or coordinates. Rail stations of DB
// (seven-digit numbers 80xxxxx in Germany) are preferred over bus stops with the same name ("Bahnhof, Siegburg").
func stationScore(q StationQuery, l vendo.Location) float64 {
	score := 0.0
	if q.Name != "" {
		score += 2 * nameSimilarity(q.Name, l.Name)
	}
	if q.HasCoords() && (l.Lat != 0 || l.Lon != 0) {
		d := distanceMeters(q.Lat, q.Lon, l.Lat, l.Lon)
		score -= math.Min(d, 3000) / 1000
	}
	rail := 0
	for _, p := range l.Products {
		if railProducts[p] {
			rail++
		}
	}
	if rail > 0 {
		score += 0.3 + 0.1*float64(rail)
	}
	if len(l.EVA) == 7 && strings.HasPrefix(l.EVA, "80") {
		score += 0.4
	}
	return score
}

// bestStation picks the best candidate; false if there is none that fits well enough.
func bestStation(q StationQuery, candidates []vendo.Location) (vendo.Location, bool) {
	if len(candidates) == 0 {
		return vendo.Location{}, false
	}
	sorted := append([]vendo.Location(nil), candidates...)
	sort.SliceStable(sorted, func(i, j int) bool { return stationScore(q, sorted[i]) > stationScore(q, sorted[j]) })
	best := sorted[0]
	if q.HasCoords() && (best.Lat != 0 || best.Lon != 0) &&
		distanceMeters(q.Lat, q.Lon, best.Lat, best.Lon) > maxStationDistance {
		return vendo.Location{}, false
	}
	if !q.HasCoords() && q.Name != "" && nameSimilarity(q.Name, best.Name) < 0.5 {
		return vendo.Location{}, false
	}
	return best, true
}

// maxStationDistance is how far a DB station may be from the given stop.
const maxStationDistance = 1500.0

// TrainQuery identifies a train at a station: its number, optionally category and start day, and its planned time
// there according to the caller's timetable (which may differ from DB's).
type TrainQuery struct {
	Number   string    // e.g. "523"
	Category string    // e.g. "ICE", optional
	Date     string    // start day yyyy-mm-dd, optional
	Time     time.Time // planned time at the station
}

// maxTimeDifference is how far DB's planned time may be from the caller's (short-notice timetable changes).
const maxTimeDifference = 90 * time.Minute

// matchBoard finds the train in a board: same number, start day at most one day apart (trains after midnight),
// planned time within maxTimeDifference; the closest in time wins, a matching category breaks ties.
func matchBoard(entries []vendo.BoardEntry, q TrainQuery) (vendo.BoardEntry, bool) {
	number := normalizeNumber(q.Number)
	if number == "" {
		return vendo.BoardEntry{}, false
	}
	var best vendo.BoardEntry
	bestScore := math.MaxFloat64
	for _, e := range entries {
		if normalizeNumber(e.Number) != number {
			continue
		}
		if !datesClose(q.Date, e.Date) {
			continue
		}
		diff := e.PlannedTime.Sub(q.Time)
		if diff < 0 {
			diff = -diff
		}
		if diff > maxTimeDifference {
			continue
		}
		score := diff.Minutes()
		if q.Category != "" && e.Category != "" && !sameCategory(q.Category, e.Category) {
			score += 30
		}
		if score < bestScore {
			best, bestScore = e, score
		}
	}
	return best, bestScore != math.MaxFloat64
}

func normalizeNumber(s string) string {
	s = strings.TrimSpace(s)
	if s == "" || strings.Trim(s, "0123456789") != "" {
		return ""
	}
	if n := strings.TrimLeft(s, "0"); n != "" {
		return n
	}
	return "0"
}

// datesClose reports whether two days (yyyy-mm-dd) are at most one day apart; unknown days match.
func datesClose(a, b string) bool {
	if a == "" || b == "" {
		return true
	}
	da, errA := time.Parse("2006-01-02", a)
	db, errB := time.Parse("2006-01-02", b)
	if errA != nil || errB != nil {
		return true
	}
	d := da.Sub(db)
	return d <= 24*time.Hour && d >= -24*time.Hour
}

// sameCategory compares train categories loosely ("ICE" = "ice", "S" = "SBAHN", "EC" ~ "IC").
func sameCategory(a, b string) bool {
	norm := func(s string) string {
		s = strings.ToUpper(strings.TrimSpace(s))
		switch s {
		case "S", "SBAHN", "S-BAHN", "DBS":
			return "S"
		case "IC", "EC", "ECE", "ICE", "RJ", "RJX", "NJ", "EN", "TGV", "FLX":
			return "FV"
		}
		return s
	}
	return norm(a) == norm(b)
}
