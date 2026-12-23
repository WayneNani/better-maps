package sources

import (
	"math"
	"math/rand/v2"
	"slices"
	"testing"
	"time"
)

func production(t *testing.T) *Set {
	t.Helper()
	s, err := Load("../../config/sources.json")
	if err != nil {
		t.Fatal(err)
	}
	return s
}

func tileAt(z int, lon, lat float64) (x, y int) {
	n := math.Exp2(float64(z))
	r := lat * math.Pi / 180
	return int((lon + 180) / 360 * n), int((1 - math.Log(math.Tan(r)+1/math.Cos(r))/math.Pi) / 2 * n)
}

func TestTileBBox(t *testing.T) {
	b := TileBBox(0, 0, 0)
	if b.MinLon != -180 || b.MaxLon != 180 || math.Abs(b.MaxLat-85.0511) > 1e-3 || math.Abs(b.MinLat+85.0511) > 1e-3 {
		t.Error(b)
	}
	x, y := tileAt(16, 6.958, 50.941)
	if b := TileBBox(16, x, y); !b.Contains(Point{6.958, 50.941}) || b.MaxLon-b.MinLon > 0.006 {
		t.Error(x, y, b)
	}
}

func TestForTile(t *testing.T) {
	s := production(t)
	bg := "s2cloudless2016"
	cases := []struct {
		name     string
		z        int
		lon, lat float64
		want     []string
	}{
		{"Köln", 16, 6.958, 50.941, []string{"nw"}},
		{"München", 14, 11.575, 48.137, []string{"by"}},
		{"Köln below the zoom of the orthophotos", 11, 6.958, 50.941, []string{bg}},
		{"Paris", 16, 2.35, 48.85, []string{bg}},
		{"Mainz/Wiesbaden, state border inside Germany", 16, 8.2725, 50.0085, []string{"rp", "he"}},
		{"Aachen, border to the Netherlands", 14, 6.02, 50.755, []string{"nw", bg}},
		{"Potsdam/Berlin", 17, 13.0905, 52.4132, []string{"bb", "be"}},
	}
	for _, c := range cases {
		x, y := tileAt(c.z, c.lon, c.lat)
		got := s.ForTile(c.z, x, y)
		if !slices.Equal(got.Sources, c.want) || got.Background != slices.Contains(c.want, bg) {
			t.Errorf("%s: %+v, want %v", c.name, got, c.want)
		}
	}
}

// Without the background a gap would stay white and be cached for weeks: check many tiles around the borders densely.
func TestForTileLeavesNoGaps(t *testing.T) {
	s := production(t)
	rnd := rand.New(rand.NewPCG(1, 2))
	var skipped, multi, needless int
	var slowest time.Duration
	for i := range 150 {
		// A tile at a random border point.
		src := &s.Sources[1+i%(len(s.Sources)-1)]
		poly := src.Coverage.Polygons[rnd.IntN(len(src.Coverage.Polygons))]
		ring := poly[rnd.IntN(len(poly))]
		p := ring[rnd.IntN(len(ring))]
		z := 12 + rnd.IntN(8)
		x, y := tileAt(z, p.Lon, p.Lat)
		begin := time.Now()
		got := s.ForTile(z, x, y)
		slowest = max(slowest, time.Since(begin))
		b := TileBBox(z, x, y)
		var near []*Coverage
		for k := range s.Sources[1:] {
			if c := s.Sources[1+k].Coverage; c.IntersectsBBox(b) {
				near = append(near, c)
			}
		}
		full := true
		const n = 9
		for j := range n * n {
			q := Point{b.MinLon + (b.MaxLon-b.MinLon)*float64(j%n)/(n-1), b.MinLat + (b.MaxLat-b.MinLat)*float64(j/n)/(n-1)}
			hit := false
			for _, c := range near {
				hit = hit || c.ContainsPoint(q)
			}
			full = full && hit
		}
		switch {
		case !got.Background && !full:
			t.Fatalf("z%d tile at %v has a gap, but no background", z, p)
		case !got.Background:
			skipped++
			if len(got.Sources) > 1 {
				multi++
			}
		case full && z >= 15:
			needless++
		}
	}
	t.Logf("%d border tiles without background (%d with several states), %d at z ≥ 15 with a background they hardly need; slowest decision %v",
		skipped, multi, needless, slowest)
	if multi < 15 {
		t.Error("state borders inside Germany should not need the background")
	}
}

func BenchmarkForTileAtBorder(b *testing.B) {
	s, err := Load("../../config/sources.json")
	if err != nil {
		b.Fatal(err)
	}
	x, y := tileAt(13, 8.2725, 50.0085)
	for b.Loop() {
		s.ForTile(13, x, y)
	}
}
