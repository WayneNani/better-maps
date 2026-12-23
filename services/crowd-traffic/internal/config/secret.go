package config

import (
	"bufio"
	"bytes"
	"errors"
	"fmt"
	"os"
	"strings"
)

// minSecretLength is the minimum length of a shared secret (openssl rand -hex 32 gives 64).
const minSecretLength = 32

// ReadSecrets reads a file with one shared secret per line (empty lines and lines starting with # are ignored).
// Several secrets are all valid, so that one can be replaced without an interruption. Errors never contain a secret.
func ReadSecrets(path string) ([]string, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var res []string
	sc := bufio.NewScanner(bytes.NewReader(data))
	for n := 1; sc.Scan(); n++ {
		line := strings.TrimSpace(sc.Text())
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		if len(line) < minSecretLength || strings.ContainsFunc(line, func(r rune) bool { return r <= ' ' || r > '~' }) {
			return nil, fmt.Errorf("%s, line %d: need at least %d printable ASCII characters without spaces", path, n, minSecretLength)
		}
		res = append(res, line)
	}
	if err := sc.Err(); err != nil {
		return nil, fmt.Errorf("%s: unreadable", path)
	}
	if len(res) == 0 {
		return nil, errors.New(path + ": no secret in the file")
	}
	return res, nil
}
