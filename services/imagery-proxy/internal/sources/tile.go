package sources

import "math"

// TileBBox returns the WGS84 box of a WebMercator tile (XYZ, origin top left).
func TileBBox(z, x, y int) BBox {
	n := math.Exp2(float64(z))
	lon := func(x int) float64 { return float64(x)/n*360 - 180 }
	lat := func(y int) float64 { return math.Atan(math.Sinh(math.Pi*(1-2*float64(y)/n))) * 180 / math.Pi }
	return BBox{MinLon: lon(x), MinLat: lat(y + 1), MaxLon: lon(x + 1), MaxLat: lat(y)}
}

// Tile is what a tile needs: the ids of the sources that MapProxy asks for it, and whether the background sources
// (without coverage) are among them.
type Tile struct {
	Sources    []string
	Background bool
}

// coverageMargin (m) keeps the background for tiles in the strip by which the coverages were widened (30 m, see
// scripts/make-coverages.py): beyond the real border the orthophotos may be empty.
const coverageMargin = 60.0

// maxSplit is how often ForTile halves a tile to find it covered by several states together. The coverages overlap by
// about 60 m along the borders, so at zoom 15 (780 m) and above 5 times are enough.
const maxSplit = 5

// ForTile returns what the tile needs. The background is left out only if the sources with a coverage cover the whole
// tile and a margin around it; where that is not certain, it is drawn.
func (s *Set) ForTile(z, x, y int) Tile {
	b := TileBBox(z, x, y)
	var t Tile
	var over []*Coverage
	for i := range s.Sources {
		if src := &s.Sources[i]; src.Coverage != nil && z >= src.MinZoom && src.Coverage.IntersectsBBox(b) {
			t.Sources = append(t.Sources, src.ID)
			over = append(over, src.Coverage)
		}
	}
	dy := coverageMargin / 111_000.0
	dx := dy / math.Cos((b.MinLat+b.MaxLat)/2*math.Pi/180)
	if len(over) > 0 && covered(over, BBox{b.MinLon - dx, b.MinLat - dy, b.MaxLon + dx, b.MaxLat + dy}, maxSplit) {
		return t
	}
	t.Background = true
	for i := range s.Sources {
		if src := &s.Sources[i]; src.Coverage == nil && z >= src.MinZoom {
			t.Sources = append(t.Sources, src.ID)
		}
	}
	return t
}

func covered(over []*Coverage, b BBox, split int) bool {
	candidates := make([]*Coverage, 0, len(over))
	for _, c := range over {
		if c.ContainsBBox(b) {
			return true
		}
		if c.IntersectsBBox(b) {
			candidates = append(candidates, c)
		}
	}
	// A single coverage that does not contain the box leaves a gap, and no coverage anyway.
	if split == 0 || len(candidates) < 2 {
		return false
	}
	lon, lat := (b.MinLon+b.MaxLon)/2, (b.MinLat+b.MaxLat)/2
	for _, q := range []BBox{{b.MinLon, b.MinLat, lon, lat}, {lon, b.MinLat, b.MaxLon, lat},
		{b.MinLon, lat, lon, b.MaxLat}, {lon, lat, b.MaxLon, b.MaxLat}} {
		if !covered(candidates, q, split-1) {
			return false
		}
	}
	return true
}
