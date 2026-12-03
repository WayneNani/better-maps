package overlay

import "testing"

func TestParseTrain(t *testing.T) {
	for in, want := range map[string][2]string{
		"ICE 523":      {"ICE", "523"},
		"ICE523":       {"ICE", "523"},
		"  IC   2013 ": {"IC", "2013"},
		"RE 5 (10512)": {"RE", "10512"},
		"RE5 (010512)": {"RE", "10512"},
		"S 12":         {"S", ""},
		"RB 82":        {"RB", ""},
		"10512":        {"", "10512"},
		"03128":        {"", "3128"},
		"NJ 40421":     {"NJ", "40421"},
		"Bus SEV":      {"BUS", ""},
		"":             {"", ""},
		"ICE 1234567":  {"ICE", ""},
		"FLX 1805":     {"FLX", "1805"},
		"ec 9":         {"EC", "9"},
		"S19 (32048)":  {"S", "32048"},
	} {
		cat, num := ParseTrain(in)
		if cat != want[0] || num != want[1] {
			t.Errorf("%q: %q %q, want %q %q", in, cat, num, want[0], want[1])
		}
	}
}
