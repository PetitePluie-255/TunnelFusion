//go:build with_gvisor

package mobile

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"testing"

	C "github.com/metacubex/mihomo/constant"
)

func TestGlobalFusionRetainsGeodataNeededForDNS(t *testing.T) {
	profile := `mode: global
dns:
  enable: true
  nameserver: [system://]
  fallback: [9.9.9.9]
  nameserver-policy:
    "geosite:private": system://
rules:
  - GEOSITE,cn,DIRECT
  - MATCH,DIRECT
`
	C.SetHomeDir(t.TempDir())
	plan := buildTestPlan(t, &profile, testTailnet())
	if !slices.Equal(plan.raw.Rule, []string{"MATCH,GLOBAL"}) {
		t.Fatalf("unexpected traffic rules: %v", plan.raw.Rule)
	}
	got := requiredGeodata(plan.raw)
	if len(got) != 2 || got[0].name != "GeoIP" || got[1].name != "GeoSite" {
		t.Fatalf("unexpected DNS datasets: %v", got)
	}
}

func TestGeodataDownloadReplacesOnlyWithValidCompleteFile(t *testing.T) {
	const body = "valid test geodata"
	directory := t.TempDir()
	final := filepath.Join(directory, "geosite.dat")
	if err := os.WriteFile(final, []byte("previous"), 0600); err != nil {
		t.Fatal(err)
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/octet-stream")
		if r.URL.Path == "/truncated" {
			w.Header().Set("Content-Length", "50")
		}
		_, _ = fmt.Fprint(w, body)
	}))
	defer server.Close()
	dataset := geoDataset{file: final, check: func(file string) bool {
		data, err := os.ReadFile(file)
		return err == nil && string(data) == body
	}}
	if err := fetchGeodata(context.Background(), server.Client(), server.URL+"/truncated", dataset); err == nil {
		t.Fatal("accepted a truncated response")
	}
	got, err := os.ReadFile(final)
	if err != nil || string(got) != "previous" {
		t.Fatalf("failed download modified the cache: %q %v", got, err)
	}
	if err := fetchGeodata(context.Background(), server.Client(), server.URL+"/valid", dataset); err != nil {
		t.Fatal(err)
	}
	got, err = os.ReadFile(final)
	if err != nil || string(got) != body {
		t.Fatalf("valid file was not installed: %q %v", got, err)
	}
	files, err := os.ReadDir(directory)
	if err != nil || len(files) != 1 {
		t.Fatalf("temporary files leaked: %v %v", files, err)
	}
}
