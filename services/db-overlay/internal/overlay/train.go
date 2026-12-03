package overlay

import (
	"regexp"
	"strings"
)

// Long-distance categories whose name is followed by the train number ("ICE 523"); after other categories a
// number is the line ("RE 5", "S 12", "RB 82").
var numberedCategories = map[string]bool{"ICE": true, "IC": true, "EC": true, "ECE": true, "IR": true, "D": true,
	"EN": true, "NJ": true, "RJ": true, "RJX": true, "TGV": true, "FLX": true, "WB": true, "ES": true, "EST": true}

var (
	reParen = regexp.MustCompile(`\((\d{1,6})\)`)
	reName  = regexp.MustCompile(`^([A-Za-zÄÖÜäöü]+)\s*(\d{1,6})$`)
)

// ParseTrain reads a train name: "ICE 523" (category and number), "RE 5 (10512)" (line with the number in
// brackets), "10512" (number only). For "S 12" or "RB 82" the number is unknown (that is the line).
func ParseTrain(s string) (category, number string) {
	s = strings.Join(strings.Fields(s), " ")
	if m := reParen.FindStringSubmatch(s); m != nil {
		rest := strings.TrimSpace(reParen.ReplaceAllString(s, ""))
		return firstWord(rest), normalizeNumber(m[1])
	}
	if n := normalizeNumber(s); n != "" {
		return "", n
	}
	if m := reName.FindStringSubmatch(s); m != nil {
		cat := strings.ToUpper(m[1])
		if numberedCategories[cat] {
			return cat, normalizeNumber(m[2])
		}
		return cat, ""
	}
	return firstWord(s), ""
}

func firstWord(s string) string {
	f := strings.Fields(s)
	if len(f) == 0 {
		return ""
	}
	w := strings.ToUpper(f[0])
	// "RE5" -> "RE"
	return strings.TrimRight(w, "0123456789")
}
