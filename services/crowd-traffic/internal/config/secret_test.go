package config

import (
	"io"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func TestSecrets(t *testing.T) {
	a, b := strings.Repeat("a", 32), strings.Repeat("b", 64)
	file := func(content string) string {
		f := filepath.Join(t.TempDir(), "secret")
		os.WriteFile(f, []byte(content), 0o600)
		return f
	}
	c, err := Parse([]string{"-relay-secret-file", file(a + "\n\n# next\n" + b + "\n")},
		envOf(map[string]string{"CROWD_EXPORT_TOKEN_FILE": file(b)}), io.Discard)
	if err != nil || !slices.Equal(c.Server.RelaySecrets, []string{a, b}) || !slices.Equal(c.Server.ExportTokens, []string{b}) {
		t.Errorf("%v %v %v", c.Server.RelaySecrets, c.Server.ExportTokens, err)
	}
	// A configured but unusable file must not leave the gateway open.
	for _, bad := range []string{"/nonexistent/x", file(""), file("# only a comment\n"), file("short"), file(a + "\nwith space" + a)} {
		_, err := Parse([]string{"-relay-secret-file", bad}, envOf(nil), io.Discard)
		if err == nil {
			t.Errorf("%s accepted", bad)
		} else if strings.Contains(err.Error(), a) || strings.Contains(err.Error(), "short") {
			t.Errorf("secret in the error: %v", err)
		}
		if _, err := Parse([]string{"-export-token-file", bad}, envOf(nil), io.Discard); err == nil {
			t.Errorf("export: %s accepted", bad)
		}
	}
}
