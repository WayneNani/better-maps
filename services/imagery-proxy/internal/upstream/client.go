// Package upstream fetches rendered tiles from MapProxy (WMTS REST:
// <base>/wmts/<layer>/<grid>/<z>/<x>/<y>.jpeg).
//
// Errors never contain the tile coordinates (they could end up in a log).
package upstream

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// MaxTileBytes bounds the size of a tile read from MapProxy.
const MaxTileBytes = 4 << 20

// ErrNotFound means MapProxy has no tile there (outside the grid).
var ErrNotFound = errors.New("upstream: no tile")

// ErrSource means that MapProxy could not render the tile because an imagery source failed or did not answer in time
// (as opposed to MapProxy itself being unreachable).
var ErrSource = errors.New("imagery source failed")

// Client is a MapProxy client.
type Client struct {
	base *url.URL
	grid string
	http *http.Client
}

// NewClient returns a client for the MapProxy at baseURL.
func NewClient(baseURL, grid string, timeout time.Duration) (*Client, error) {
	u, err := url.Parse(baseURL)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		return nil, fmt.Errorf("upstream: invalid URL %q", baseURL)
	}
	if !ValidName(grid) {
		return nil, errors.New("upstream: invalid grid")
	}
	return &Client{base: u, grid: grid, http: &http.Client{
		Timeout: timeout,
		// MapProxy never redirects; don't follow anything elsewhere.
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}}, nil
}

// ValidName reports whether name can be used as layer or grid in a URL path.
func ValidName(name string) bool { return name != "" && !strings.ContainsAny(name, "/?#") }

// TileURL returns the MapProxy URL of a tile of a layer.
func (c *Client) TileURL(layer string, z, x, y int) string {
	u := *c.base
	u.Path = strings.TrimSuffix(u.Path, "/") + "/wmts/" + layer + "/" + c.grid + "/" +
		strconv.Itoa(z) + "/" + strconv.Itoa(x) + "/" + strconv.Itoa(y) + ".jpeg"
	u.RawQuery = ""
	return u.String()
}

// Tile fetches one tile of a layer.
func (c *Client) Tile(ctx context.Context, layer string, z, x, y int) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.TileURL(layer, z, x, y), nil)
	if err != nil {
		return nil, errors.New("upstream: bad request")
	}
	resp, err := c.http.Do(req)
	if err != nil {
		// *url.Error contains the URL (and with it the coordinates): keep only the cause.
		var ue *url.Error
		if errors.As(err, &ue) {
			err = ue.Err
		}
		if isTimeout(err) {
			return nil, fmt.Errorf("upstream: %w: %w", ErrSource, err)
		}
		return nil, fmt.Errorf("upstream: %w", err)
	}
	defer resp.Body.Close()
	switch {
	case resp.StatusCode == http.StatusNotFound:
		io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10))
		return nil, ErrNotFound
	case resp.StatusCode >= 500:
		io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10))
		return nil, fmt.Errorf("upstream: %w: status %d", ErrSource, resp.StatusCode)
	case resp.StatusCode != http.StatusOK:
		io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10))
		return nil, fmt.Errorf("upstream: status %d", resp.StatusCode)
	}
	if ct := resp.Header.Get("Content-Type"); !strings.HasPrefix(ct, "image/") {
		return nil, fmt.Errorf("upstream: unexpected content type %q", ct)
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, MaxTileBytes+1))
	if err != nil {
		return nil, fmt.Errorf("upstream: read: %w", err)
	}
	if len(data) > MaxTileBytes {
		return nil, errors.New("upstream: tile too large")
	}
	if len(data) == 0 {
		return nil, errors.New("upstream: empty tile")
	}
	return data, nil
}

func isTimeout(err error) bool {
	var ne net.Error
	return errors.Is(err, context.DeadlineExceeded) || (errors.As(err, &ne) && ne.Timeout())
}
