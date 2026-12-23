package server

import (
	"bytes"
	"compress/gzip"
	"io"
	"net/http"
	"testing"
)

func TestGzip(t *testing.T) {
	e := newEnv(t, berlin("2026-11-26 05:00"))
	do := func(path, encoding string) (*http.Response, []byte) {
		t.Helper()
		req, _ := http.NewRequest("GET", e.srv.URL+path, nil)
		req.Header.Set("Authorization", "Bearer "+token)
		req.Header.Set("Accept-Encoding", encoding) // turns off the transparent decompression
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		data, err := io.ReadAll(res.Body)
		if err != nil {
			t.Fatal(err)
		}
		return res, data
	}
	const path = "/v1/departures?name=Siegburg%2FBonn&lat=50.7936&lon=7.2034&when=2026-11-26T05:30:00%2B01:00&duration=60"
	res, plain := do(path, "identity")
	if res.StatusCode != 200 || res.Header.Get("Content-Encoding") != "" || res.Header.Get("Vary") != "Accept-Encoding" {
		t.Fatal(res.StatusCode, res.Header)
	}
	if len(plain) < minGzipBytes {
		t.Fatalf("only %d bytes, not a useful test", len(plain))
	}
	res, packed := do(path, "gzip")
	if res.Header.Get("Content-Encoding") != "gzip" || res.Header.Get("Vary") != "Accept-Encoding" ||
		res.Header.Get("Cache-Control") != "private, max-age=30" {
		t.Fatal(res.Header)
	}
	zr, err := gzip.NewReader(bytes.NewReader(packed))
	if err != nil {
		t.Fatal(err)
	}
	if unpacked, err := io.ReadAll(zr); err != nil || !bytes.Equal(unpacked, plain) {
		t.Errorf("different content (%v)", err)
	}
	if len(packed)*2 > len(plain) {
		t.Errorf("%d of %d bytes", len(packed), len(plain))
	}
	for _, enc := range []string{"gzip;q=0", "br"} {
		if res, data := do(path, enc); res.Header.Get("Content-Encoding") != "" || !bytes.Equal(data, plain) {
			t.Errorf("%q: compressed", enc)
		}
	}
}
