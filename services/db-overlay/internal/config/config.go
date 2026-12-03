// Package config reads the configuration from command-line flags and environment variables. Flags take precedence
// over environment variables, which take precedence over the built-in defaults. Tokens are never configured on the
// command line (visible in the process list), only as a file of hashes.
package config

import (
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/WayneNani/better-maps/services/db-overlay/internal/guard"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/overlay"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/server"
	"github.com/WayneNani/better-maps/services/db-overlay/internal/vendo"
)

// DefaultUserAgent names the software honestly, without any personal data. Operators may set their own (e.g. with
// a contact), but must not pretend to be the DB Navigator app or a browser.
const DefaultUserAgent = "better-maps-db-overlay/1.0 (self-hosted; unofficial client)"

// Config holds all settings.
type Config struct {
	Listen       string
	TokensFile   string
	LogLevel     slog.Level
	ReloadTokens time.Duration
	Server       server.Config
	Guard        guard.Config
	Overlay      overlay.Config
	Vendo        vendo.Config
}

// Parse parses args (without program name) and the environment.
func Parse(args []string, env func(string) string, out io.Writer) (Config, error) {
	var c Config
	var errs []error
	str := func(key, def string) string {
		if v := strings.TrimSpace(env(key)); v != "" {
			return v
		}
		return def
	}
	num := func(key string, def float64) float64 {
		v := strings.TrimSpace(env(key))
		if v == "" {
			return def
		}
		f, err := strconv.ParseFloat(v, 64)
		if err != nil {
			errs = append(errs, fmt.Errorf("%s: %w", key, err))
			return def
		}
		return f
	}
	dur := func(key string, def time.Duration) time.Duration {
		v := strings.TrimSpace(env(key))
		if v == "" {
			return def
		}
		d, err := time.ParseDuration(v)
		if err != nil {
			errs = append(errs, fmt.Errorf("%s: %w", key, err))
			return def
		}
		return d
	}

	sd, gd, od := server.DefaultConfig(), guard.DefaultConfig(), overlay.DefaultConfig()
	c.Server, c.Guard, c.Overlay = sd, gd, od
	fs := flag.NewFlagSet("db-overlay", flag.ContinueOnError)
	fs.SetOutput(out)
	fs.StringVar(&c.Listen, "listen", str("DBO_LISTEN", ":8080"), "listen address (env DBO_LISTEN)")
	fs.StringVar(&c.TokensFile, "tokens-file", str("DBO_TOKENS_FILE", ""), "file with the token hashes of the devices (env DBO_TOKENS_FILE)")
	fs.DurationVar(&c.ReloadTokens, "reload-tokens", dur("DBO_RELOAD_TOKENS", 30*time.Second), "check the token file for changes this often, 0 = only on SIGHUP (env DBO_RELOAD_TOKENS)")
	fs.Float64Var(&c.Server.RatePerMinute, "rate-per-minute", num("DBO_RATE_PER_MINUTE", sd.RatePerMinute), "requests per minute and device, 0 = unlimited (env DBO_RATE_PER_MINUTE)")
	burst := fs.Int("rate-burst", int(num("DBO_RATE_BURST", float64(sd.RateBurst))), "requests per device at once (env DBO_RATE_BURST)")
	fs.Float64Var(&c.Guard.PerMinute, "upstream-per-minute", num("DBO_UPSTREAM_PER_MINUTE", gd.PerMinute), "requests to DB per minute, all devices together (env DBO_UPSTREAM_PER_MINUTE)")
	upBurst := fs.Int("upstream-burst", int(num("DBO_UPSTREAM_BURST", float64(gd.Burst))), "requests to DB at once (env DBO_UPSTREAM_BURST)")
	fs.DurationVar(&c.Guard.BlockedPause, "blocked-pause", dur("DBO_BLOCKED_PAUSE", gd.BlockedPause), "first pause after DB blocked the service (env DBO_BLOCKED_PAUSE)")
	fs.DurationVar(&c.Overlay.BoardTTL, "board-ttl", dur("DBO_BOARD_TTL", od.BoardTTL), "cache lifetime of departure boards (env DBO_BOARD_TTL)")
	fs.DurationVar(&c.Overlay.TripTTL, "trip-ttl", dur("DBO_TRIP_TTL", od.TripTTL), "cache lifetime of train runs (env DBO_TRIP_TTL)")
	fs.StringVar(&c.Vendo.BaseURL, "upstream-url", str("DBO_UPSTREAM_URL", vendo.DefaultBaseURL), "DB Navigator endpoint base (env DBO_UPSTREAM_URL)")
	fs.StringVar(&c.Vendo.UserAgent, "user-agent", str("DBO_USER_AGENT", DefaultUserAgent), "User-Agent of the requests to DB (env DBO_USER_AGENT)")
	fs.StringVar(&c.Vendo.Language, "language", str("DBO_LANGUAGE", "en,de"), "Accept-Language of the requests to DB (env DBO_LANGUAGE)")
	fs.DurationVar(&c.Vendo.Timeout, "upstream-timeout", dur("DBO_UPSTREAM_TIMEOUT", 10*time.Second), "timeout of a request to DB (env DBO_UPSTREAM_TIMEOUT)")
	level := fs.String("log-level", str("DBO_LOG_LEVEL", "info"), "log level: debug, info, warn, error (env DBO_LOG_LEVEL)")
	if err := fs.Parse(args); err != nil {
		return c, err
	}
	if fs.NArg() > 0 {
		errs = append(errs, fmt.Errorf("unexpected arguments: %v", fs.Args()))
	}
	c.Server.RateBurst = *burst
	c.Guard.Burst = *upBurst

	if c.TokensFile == "" {
		errs = append(errs, errors.New("no token file (-tokens-file / DBO_TOKENS_FILE): every request would be rejected"))
	}
	if c.Server.RatePerMinute < 0 || (c.Server.RatePerMinute > 0 && c.Server.RateBurst < 1) {
		errs = append(errs, errors.New("rate-per-minute must be >= 0 and rate-burst >= 1"))
	}
	// DB is never asked without a limit: the service exists to be polite.
	if c.Guard.PerMinute <= 0 || c.Guard.PerMinute > 120 || c.Guard.Burst < 1 || c.Guard.Burst > 60 {
		errs = append(errs, errors.New("upstream-per-minute must be in (0, 120] and upstream-burst in [1, 60]"))
	}
	if c.Guard.BlockedPause < time.Minute {
		errs = append(errs, errors.New("blocked-pause must be at least 1m"))
	}
	if c.Overlay.BoardTTL < 10*time.Second || c.Overlay.TripTTL < 10*time.Second {
		errs = append(errs, errors.New("board-ttl and trip-ttl must be at least 10s"))
	}
	if c.ReloadTokens < 0 {
		errs = append(errs, errors.New("reload-tokens must be >= 0"))
	}
	if u, err := url.Parse(c.Vendo.BaseURL); err != nil || (u.Scheme != "https" && u.Scheme != "http") || u.Host == "" {
		errs = append(errs, errors.New("upstream-url must be an http(s) URL"))
	}
	if ua := strings.ToLower(c.Vendo.UserAgent); strings.Contains(ua, "dbnavigator") || strings.Contains(ua, "mozilla") {
		errs = append(errs, errors.New("user-agent must name this service, not the DB Navigator app or a browser"))
	}
	if c.Vendo.Timeout <= 0 || c.Vendo.Timeout > time.Minute {
		errs = append(errs, errors.New("upstream-timeout must be in (0, 1m]"))
	}
	if err := c.LogLevel.UnmarshalText([]byte(*level)); err != nil {
		errs = append(errs, fmt.Errorf("log-level: %w", err))
	}
	return c, errors.Join(errs...)
}
