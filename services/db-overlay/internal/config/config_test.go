package config

import (
	"io"
	"strings"
	"testing"
	"time"

	"github.com/WayneNani/better-maps/services/db-overlay/internal/vendo"
)

func envOf(m map[string]string) func(string) string { return func(k string) string { return m[k] } }

func TestDefaults(t *testing.T) {
	c, err := Parse(nil, envOf(map[string]string{"DBO_TOKENS_FILE": "/t"}), io.Discard)
	if err != nil {
		t.Fatal(err)
	}
	if c.Listen != ":8080" || c.Guard.PerMinute != 30 || c.Guard.Burst != 10 || c.Overlay.BoardTTL != 45*time.Second ||
		c.Vendo.BaseURL != vendo.DefaultBaseURL || c.Vendo.UserAgent != DefaultUserAgent || c.Server.RatePerMinute != 120 {
		t.Errorf("%+v", c)
	}
}

func TestEnvAndFlags(t *testing.T) {
	c, err := Parse([]string{"-upstream-per-minute", "12"}, envOf(map[string]string{
		"DBO_TOKENS_FILE": "/t", "DBO_UPSTREAM_PER_MINUTE": "20", "DBO_BOARD_TTL": "60s", "DBO_RATE_BURST": "5",
		"DBO_LOG_LEVEL": "debug"}), io.Discard)
	if err != nil {
		t.Fatal(err)
	}
	if c.Guard.PerMinute != 12 || c.Overlay.BoardTTL != time.Minute || c.Server.RateBurst != 5 || c.LogLevel.String() != "DEBUG" {
		t.Errorf("%+v", c)
	}
}

func TestInvalid(t *testing.T) {
	for name, env := range map[string]map[string]string{
		"no tokens":       {},
		"no limit":        {"DBO_TOKENS_FILE": "/t", "DBO_UPSTREAM_PER_MINUTE": "0"},
		"too many":        {"DBO_TOKENS_FILE": "/t", "DBO_UPSTREAM_PER_MINUTE": "500"},
		"short pause":     {"DBO_TOKENS_FILE": "/t", "DBO_BLOCKED_PAUSE": "5s"},
		"short ttl":       {"DBO_TOKENS_FILE": "/t", "DBO_TRIP_TTL": "1s"},
		"app user agent":  {"DBO_TOKENS_FILE": "/t", "DBO_USER_AGENT": "DBNavigator/Android/26.8.0"},
		"browser":         {"DBO_TOKENS_FILE": "/t", "DBO_USER_AGENT": "Mozilla/5.0"},
		"bad url":         {"DBO_TOKENS_FILE": "/t", "DBO_UPSTREAM_URL": "ftp://x"},
		"bad duration":    {"DBO_TOKENS_FILE": "/t", "DBO_BOARD_TTL": "soon"},
		"bad number":      {"DBO_TOKENS_FILE": "/t", "DBO_RATE_PER_MINUTE": "many"},
		"bad level":       {"DBO_TOKENS_FILE": "/t", "DBO_LOG_LEVEL": "loud"},
		"bad timeout":     {"DBO_TOKENS_FILE": "/t", "DBO_UPSTREAM_TIMEOUT": "5m"},
		"negative reload": {"DBO_TOKENS_FILE": "/t", "DBO_RELOAD_TOKENS": "-1s"},
	} {
		if _, err := Parse(nil, envOf(env), io.Discard); err == nil {
			t.Errorf("%s accepted", name)
		}
	}
	if _, err := Parse([]string{"extra"}, envOf(map[string]string{"DBO_TOKENS_FILE": "/t"}), io.Discard); err == nil ||
		!strings.Contains(err.Error(), "unexpected") {
		t.Errorf("extra argument: %v", err)
	}
}
