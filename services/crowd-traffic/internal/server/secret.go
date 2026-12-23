package server

import (
	"crypto/sha256"
	"crypto/subtle"
	"net/http"
	"strings"
)

// RelaySecretHeader carries the shared secret of relay and gateway.
const RelaySecretHeader = "Relay-Secret"

// secrets is a set of accepted secrets, kept as hashes. An empty set accepts everything.
type secrets [][sha256.Size]byte

func newSecrets(values []string) secrets {
	var s secrets
	for _, v := range values {
		s = append(s, sha256.Sum256([]byte(v)))
	}
	return s
}

// match compares in constant time, independent of the length and of which secret matches.
func (s secrets) match(v string) bool {
	h := sha256.Sum256([]byte(v))
	ok := 0
	for i := range s {
		ok |= subtle.ConstantTimeCompare(h[:], s[i][:])
	}
	return len(s) == 0 || ok == 1
}

// exportAllowed checks the optional Bearer token of the exports and writes the 401 answer.
func (s *Server) exportAllowed(w http.ResponseWriter, r *http.Request) bool {
	scheme, token, _ := strings.Cut(r.Header.Get("Authorization"), " ")
	if !strings.EqualFold(scheme, "Bearer") {
		token = ""
	}
	if s.exportTokens.match(strings.TrimSpace(token)) {
		return true
	}
	w.Header().Set("WWW-Authenticate", `Bearer realm="crowd-traffic"`)
	http.Error(w, "unauthorized", http.StatusUnauthorized)
	return false
}
