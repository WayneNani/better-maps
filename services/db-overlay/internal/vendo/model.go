package vendo

import (
	"bytes"
	"encoding/json"
	"strconv"
	"strings"
	"time"
)

// Location is a station (or stop) of DB.
type Location struct {
	// ID is DB's location id ("A=1@O=Köln Hbf@X=…@Y=…@U=80@L=8000207@…"), used to request a board.
	ID       string   `json:"-"`
	EVA      string   `json:"eva"`
	Name     string   `json:"name"`
	Lat      float64  `json:"lat,omitempty"`
	Lon      float64  `json:"lon,omitempty"`
	Products []string `json:"-"`
	// Distance in meters (nearby search only).
	Distance int `json:"-"`
}

// BoardEntry is one departure of a board.
type BoardEntry struct {
	TripID    string `json:"tripId"`
	Line      string `json:"line"`               // e.g. "ICE 22", "RE1", "S19", "Bus RE6"
	Category  string `json:"category,omitempty"` // e.g. "ICE", "RE", "S", "Bus", "NX"
	Number    string `json:"number,omitempty"`   // train number, e.g. "22", "26841", "32048"
	Product   string `json:"product,omitempty"`  // DB product class, e.g. "ICE", "RB", "SBAHN", "SONSTIGE"
	Direction string `json:"direction,omitempty"`
	// Date is the start day of the train run (yyyy-mm-dd) from the trip id, if known.
	Date string `json:"date,omitempty"`
	// Stop is the stop of the departure: the requested station or a stop that belongs to it.
	Stop            Location   `json:"stop"`
	PlannedTime     time.Time  `json:"plannedTime"`
	Time            *time.Time `json:"time,omitempty"` // prognosis, nil without realtime data
	PlannedPlatform string     `json:"plannedPlatform,omitempty"`
	Platform        string     `json:"platform,omitempty"` // changed platform, if any
	Cancelled       bool       `json:"cancelled,omitempty"`
	Remarks         []string   `json:"remarks,omitempty"`
}

// Trip is the run of a train.
type Trip struct {
	ID        string   `json:"id"`
	Line      string   `json:"line"`
	Category  string   `json:"category,omitempty"`
	Number    string   `json:"number,omitempty"`
	Direction string   `json:"direction,omitempty"`
	Operator  string   `json:"operator,omitempty"`
	Date      string   `json:"date,omitempty"` // start day, yyyy-mm-dd
	Cancelled bool     `json:"cancelled,omitempty"`
	Remarks   []string `json:"remarks,omitempty"`
	Stops     []Stop   `json:"stops"`
}

// Stop is a stop of a train run. Arrival and Departure are the prognoses (nil without realtime data).
type Stop struct {
	Station          Location   `json:"station"`
	PlannedArrival   *time.Time `json:"plannedArrival,omitempty"`
	Arrival          *time.Time `json:"arrival,omitempty"`
	PlannedDeparture *time.Time `json:"plannedDeparture,omitempty"`
	Departure        *time.Time `json:"departure,omitempty"`
	PlannedPlatform  string     `json:"plannedPlatform,omitempty"`
	Platform         string     `json:"platform,omitempty"`
	Cancelled        bool       `json:"cancelled,omitempty"`
	Additional       bool       `json:"additional,omitempty"` // extra stop, not in the timetable
	Remarks          []string   `json:"remarks,omitempty"`
}

// flexString accepts a JSON string or number (DB is not consistent, e.g. train numbers).
type flexString string

func (f *flexString) UnmarshalJSON(b []byte) error {
	b = bytes.TrimSpace(b)
	if len(b) == 0 || string(b) == "null" {
		*f = ""
		return nil
	}
	if b[0] == '"' {
		var s string
		if err := json.Unmarshal(b, &s); err != nil {
			return err
		}
		*f = flexString(s)
		return nil
	}
	*f = flexString(b)
	return nil
}

// flexBool accepts a JSON boolean or anything else (taken as false).
type flexBool bool

func (f *flexBool) UnmarshalJSON(b []byte) error {
	*f = flexBool(string(bytes.TrimSpace(b)) == "true")
	return nil
}

type rawNote struct {
	Key          flexString `json:"key"`
	Type         flexString `json:"type"`
	Text         flexString `json:"text"`
	Value        flexString `json:"value"`
	Ueberschrift flexString `json:"ueberschrift"`
}

type rawPosition struct {
	Latitude  float64 `json:"latitude"`
	Longitude float64 `json:"longitude"`
}

type rawLocation struct {
	LocationID  flexString   `json:"locationId"`
	Name        flexString   `json:"name"`
	EvaNr       flexString   `json:"evaNr"`
	Coordinates *rawPosition `json:"coordinates"`
	Position    *rawPosition `json:"position"`
	Products    []flexString `json:"products"`
	Distance    float64      `json:"distance"`
}

func (l rawLocation) parse() Location {
	loc := Location{ID: string(l.LocationID), EVA: strings.TrimLeft(string(l.EvaNr), "0"), Name: string(l.Name),
		Distance: int(l.Distance)}
	if loc.EVA == "" {
		loc.EVA = locationField(loc.ID, "L")
	}
	if loc.Name == "" {
		loc.Name = locationField(loc.ID, "O")
	}
	p := l.Coordinates
	if p == nil {
		p = l.Position
	}
	if p != nil {
		loc.Lat, loc.Lon = p.Latitude, p.Longitude
	} else if x, y := locationField(loc.ID, "X"), locationField(loc.ID, "Y"); x != "" && y != "" {
		xi, errX := strconv.Atoi(x)
		yi, errY := strconv.Atoi(y)
		if errX == nil && errY == nil {
			loc.Lat, loc.Lon = float64(yi)/1e6, float64(xi)/1e6
		}
	}
	for _, pr := range l.Products {
		loc.Products = append(loc.Products, string(pr))
	}
	return loc
}

// locationField returns a field of a location id like "A=1@O=Köln Hbf@L=8000207@".
func locationField(id, key string) string {
	for _, part := range strings.Split(id, "@") {
		if k, v, ok := strings.Cut(part, "="); ok && k == key {
			return v
		}
	}
	return ""
}

func parseLocations(raw []rawLocation) []Location {
	out := make([]Location, 0, len(raw))
	for _, l := range raw {
		loc := l.parse()
		if loc.EVA != "" && loc.Name != "" {
			out = append(out, loc)
		}
	}
	return out
}

type rawBoard struct {
	Positions []rawBoardEntry `json:"bahnhofstafelAbfahrtPositionen"`
}

type rawBoardEntry struct {
	ZuglaufID       flexString  `json:"zuglaufId"`
	Kurztext        flexString  `json:"kurztext"`
	Mitteltext      flexString  `json:"mitteltext"`
	Zugnummer       flexString  `json:"zugnummer"`
	VmNummer        flexString  `json:"verkehrsmittelNummer"`
	ProduktGattung  flexString  `json:"produktGattung"`
	Richtung        flexString  `json:"richtung"`
	AbfrageOrt      rawLocation `json:"abfrageOrt"`
	AbgangsDatum    flexString  `json:"abgangsDatum"`
	EzAbgangsDatum  flexString  `json:"ezAbgangsDatum"`
	Gleis           flexString  `json:"gleis"`
	EzGleis         flexString  `json:"ezGleis"`
	EchtzeitNotizen []rawNote   `json:"echtzeitNotizen"`
	HimNotizen      []rawNote   `json:"himNotizen"`
	Cancelled       flexBool    `json:"cancelled"`
	Canceled        flexBool    `json:"canceled"`
}

func (r rawBoardEntry) parse() (BoardEntry, bool) {
	planned, ok := parseTime(string(r.AbgangsDatum))
	if !ok || r.ZuglaufID == "" {
		return BoardEntry{}, false
	}
	e := BoardEntry{
		TripID:          string(r.ZuglaufID),
		Line:            strings.Join(strings.Fields(string(r.Mitteltext)), " "),
		Category:        strings.TrimSpace(string(r.Kurztext)),
		Number:          trainNumber(string(r.Zugnummer), string(r.VmNummer)),
		Product:         string(r.ProduktGattung),
		Direction:       string(r.Richtung),
		Date:            TripIDDate(string(r.ZuglaufID)),
		Stop:            r.AbfrageOrt.parse(),
		PlannedTime:     planned,
		PlannedPlatform: strings.TrimSpace(string(r.Gleis)),
		Cancelled:       bool(r.Cancelled) || bool(r.Canceled) || anyCancelled(r.EchtzeitNotizen),
		Remarks:         remarks(r.EchtzeitNotizen, r.HimNotizen),
	}
	if t, ok := parseTime(string(r.EzAbgangsDatum)); ok {
		e.Time = &t
	}
	if p := strings.TrimSpace(string(r.EzGleis)); p != "" && p != e.PlannedPlatform {
		e.Platform = p
	}
	return e, true
}

type rawTrip struct {
	Kurztext        flexString `json:"kurztext"`
	Mitteltext      flexString `json:"mitteltext"`
	Zugnummer       flexString `json:"zugnummer"`
	VmNummer        flexString `json:"verkehrsmittelNummer"`
	Richtung        flexString `json:"richtung"`
	Reisetag        flexString `json:"reisetag"`
	Halte           []rawStop  `json:"halte"`
	EchtzeitNotizen []rawNote  `json:"echtzeitNotizen"`
	HimNotizen      []rawNote  `json:"himNotizen"`
	Cancelled       flexBool   `json:"cancelled"`
	Echtzeitpos     *struct {
		Basis *struct {
			Admin *struct {
				Name flexString `json:"betreiberName"`
			} `json:"headerAdministration"`
		} `json:"basisInformationen"`
	} `json:"echtzeitposition"`
}

type rawStop struct {
	Ort             rawLocation `json:"ort"`
	AnkunftsDatum   flexString  `json:"ankunftsDatum"`
	EzAnkunftsDatum flexString  `json:"ezAnkunftsDatum"`
	AbgangsDatum    flexString  `json:"abgangsDatum"`
	EzAbgangsDatum  flexString  `json:"ezAbgangsDatum"`
	Gleis           flexString  `json:"gleis"`
	EzGleis         flexString  `json:"ezGleis"`
	EchtzeitNotizen []rawNote   `json:"echtzeitNotizen"`
	HimNotizen      []rawNote   `json:"himNotizen"`
	Zusatzhalt      flexBool    `json:"istZusatzhalt"`
	Cancelled       flexBool    `json:"cancelled"`
}

func (r rawTrip) parse(id string) Trip {
	t := Trip{
		ID:        id,
		Line:      strings.Join(strings.Fields(string(r.Mitteltext)), " "),
		Category:  strings.TrimSpace(string(r.Kurztext)),
		Number:    trainNumber(string(r.Zugnummer), string(r.VmNummer)),
		Direction: string(r.Richtung),
		Date:      string(r.Reisetag),
		Remarks:   remarks(r.EchtzeitNotizen, r.HimNotizen),
	}
	if t.Date == "" {
		t.Date = TripIDDate(id)
	}
	if p := r.Echtzeitpos; p != nil && p.Basis != nil && p.Basis.Admin != nil {
		t.Operator = string(p.Basis.Admin.Name)
	}
	allCancelled := len(r.Halte) > 0
	for _, h := range r.Halte {
		s := Stop{
			Station:         h.Ort.parse(),
			PlannedPlatform: strings.TrimSpace(string(h.Gleis)),
			Cancelled:       bool(h.Cancelled) || anyCancelled(h.EchtzeitNotizen),
			Additional:      bool(h.Zusatzhalt),
			Remarks:         remarks(h.EchtzeitNotizen, h.HimNotizen),
		}
		s.PlannedArrival = timePtr(string(h.AnkunftsDatum))
		s.Arrival = timePtr(string(h.EzAnkunftsDatum))
		s.PlannedDeparture = timePtr(string(h.AbgangsDatum))
		s.Departure = timePtr(string(h.EzAbgangsDatum))
		if p := strings.TrimSpace(string(h.EzGleis)); p != "" && p != s.PlannedPlatform {
			s.Platform = p
		}
		allCancelled = allCancelled && s.Cancelled
		t.Stops = append(t.Stops, s)
	}
	t.Cancelled = bool(r.Cancelled) || anyCancelled(r.EchtzeitNotizen) || allCancelled
	return t
}

// trainNumber returns the first of the candidates that is a number, without leading zeros.
func trainNumber(candidates ...string) string {
	for _, c := range candidates {
		c = strings.TrimSpace(c)
		if c == "" || strings.Trim(c, "0123456789") != "" {
			continue
		}
		if n := strings.TrimLeft(c, "0"); n != "" {
			return n
		}
		return "0"
	}
	return ""
}

// cancelPhrases mark a cancelled stop or trip in realtime notes (German and English, as the app shows them).
var cancelPhrases = []string{"halt entfällt", "halt fällt aus", "stop cancelled", "stop canceled",
	"fahrt fällt aus", "zug fällt aus", "trip cancelled", "trip canceled", "train cancelled", "train canceled",
	"journey cancelled", "fällt heute aus", "fällt aus"}

func anyCancelled(notes []rawNote) bool {
	for _, n := range notes {
		if isCancelNote(n) {
			return true
		}
	}
	return false
}

func isCancelNote(n rawNote) bool {
	key := strings.ToLower(string(n.Key))
	if key == "text.realtime.stop.cancelled" || key == "text.realtime.connection.cancelled" ||
		string(n.Type) == "HALT_AUSFALL" || string(n.Type) == "FAHRT_AUSFALL" {
		return true
	}
	text := strings.ToLower(strings.TrimSpace(string(n.Text) + " " + string(n.Value)))
	for _, p := range cancelPhrases {
		if strings.Contains(text, p) {
			// "Bordbistro fällt aus" is not a cancellation of the train; only short notes are taken.
			return p != "fällt aus" || len(text) <= 40 && !strings.Contains(text, "bistro") &&
				!strings.Contains(text, "restaurant") && !strings.Contains(text, "klima")
		}
	}
	return false
}

// remarks are the texts of realtime and disruption notes (not the train attributes like "Wi-Fi").
func remarks(lists ...[]rawNote) []string {
	var out []string
	seen := map[string]bool{}
	for _, list := range lists {
		for _, n := range list {
			text := strings.TrimSpace(string(n.Text))
			if text == "" {
				text = strings.TrimSpace(string(n.Value))
			}
			if h := strings.TrimSpace(string(n.Ueberschrift)); h != "" && !strings.HasPrefix(text, h) {
				text = strings.TrimSpace(h + " " + text)
			}
			if text == "" || seen[text] {
				continue
			}
			if len(text) > 500 {
				text = text[:500]
			}
			seen[text] = true
			out = append(out, text)
		}
	}
	return out
}

func parseTime(s string) (time.Time, bool) {
	s = strings.TrimSpace(s)
	if s == "" {
		return time.Time{}, false
	}
	t, err := time.Parse(time.RFC3339, s)
	if err != nil {
		return time.Time{}, false
	}
	return t, true
}

func timePtr(s string) *time.Time {
	if t, ok := parseTime(s); ok {
		return &t
	}
	return nil
}

// ValidTripID reports whether id looks like a DB trip id ("2|#VN#1#ST#…#").
func ValidTripID(id string) bool {
	if len(id) < 10 || len(id) > 600 || !strings.HasPrefix(id, "2|#") {
		return false
	}
	for _, r := range id {
		if r < 0x20 || r == 0x7f {
			return false
		}
	}
	return true
}

// TripIDDate returns the start day (yyyy-mm-dd) encoded in a trip id ("…#DA#31226#…" = 3 Dec 2026), or "".
func TripIDDate(id string) string {
	da := tripIDField(id, "DA")
	if len(da) < 5 || len(da) > 6 || strings.Trim(da, "0123456789") != "" {
		return ""
	}
	day, _ := strconv.Atoi(da[:len(da)-4])
	month, _ := strconv.Atoi(da[len(da)-4 : len(da)-2])
	year, _ := strconv.Atoi(da[len(da)-2:])
	if day < 1 || day > 31 || month < 1 || month > 12 {
		return ""
	}
	d := time.Date(2000+year, time.Month(month), day, 12, 0, 0, 0, time.UTC)
	if d.Day() != day {
		return ""
	}
	return d.Format("2006-01-02")
}

// tripIDField returns a field of a trip id like "2|#VN#1#…#DA#31226#…#".
func tripIDField(id, key string) string {
	parts := strings.Split(id, "#")
	for i := 0; i+1 < len(parts); i++ {
		if parts[i] == key {
			return parts[i+1]
		}
	}
	return ""
}
