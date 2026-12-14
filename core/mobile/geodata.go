package mobile

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"github.com/metacubex/mihomo/component/geodata/memconservative"
	"github.com/metacubex/mihomo/component/mmdb"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"golang.org/x/sync/errgroup"
)

type geoDataset struct {
	name  string
	file  string
	url   string
	check func(string) bool
}

var (
	geoIPRule   = regexp.MustCompile(`(?:^|\()\s*GEOIP\s*,`)
	geoSiteRule = regexp.MustCompile(`(?:^|\()\s*GEOSITE\s*,`)
	geoASNRule  = regexp.MustCompile(`(?:^|\()\s*IP-ASN\s*,`)
)

func requiredGeodata(raw *config.RawConfig) []geoDataset {
	dns := raw.DNS
	ip := len(dns.Fallback) != 0 && dns.FallbackFilter.GeoIP
	site := len(dns.Fallback) != 0 && len(dns.FallbackFilter.GeoSite) != 0
	var asn bool
	checkRules := func(rules []string) {
		for _, rule := range rules {
			ip = ip || geoIPRule.MatchString(rule)
			site = site || geoSiteRule.MatchString(rule)
			asn = asn || geoASNRule.MatchString(rule)
		}
	}
	checkRules(raw.Rule)
	for _, rules := range raw.SubRules {
		checkRules(rules)
	}
	if dns.EnhancedMode == C.DNSFakeIP {
		if dns.FakeIPFilterMode == C.FilterRule {
			checkRules(dns.FakeIPFilter)
		} else {
			for _, entry := range dns.FakeIPFilter {
				site = site || strings.HasPrefix(strings.ToLower(entry), "geosite:")
			}
		}
	}
	for pair := dns.NameServerPolicy.Oldest(); pair != nil; pair = pair.Next() {
		site = site || strings.HasPrefix(strings.ToLower(pair.Key), "geosite:")
	}
	for pair := dns.ProxyServerNameserverPolicy.Oldest(); pair != nil; pair = pair.Next() {
		site = site || strings.HasPrefix(strings.ToLower(pair.Key), "geosite:")
	}
	var datasets []geoDataset
	if ip && raw.GeodataMode {
		datasets = append(datasets, geoDataset{"GeoIP", C.Path.GeoIP(), raw.GeoXUrl.GeoIp, verifyGeoDAT})
	} else if ip {
		datasets = append(datasets, geoDataset{"GeoIP", C.Path.MMDB(), raw.GeoXUrl.Mmdb, mmdb.Verify})
	}
	if site {
		datasets = append(datasets, geoDataset{"GeoSite", C.Path.GeoSite(), raw.GeoXUrl.GeoSite, verifyGeoDAT})
	}
	if asn {
		datasets = append(datasets, geoDataset{"ASN", C.Path.ASN(), raw.GeoXUrl.ASN, mmdb.Verify})
	}
	return datasets
}

func verifyGeoDAT(file string) bool {
	data, err := memconservative.Decode(file, "CN")
	return err == nil && len(data) > 0
}

func prepareGeodata(ctx context.Context, raw *config.RawConfig, client *http.Client) error {
	group, ctx := errgroup.WithContext(ctx)
	for _, data := range requiredGeodata(raw) {
		group.Go(func() error {
			if file, err := os.Stat(data.file); err == nil && file.Size() > 0 &&
				file.Mode().IsRegular() && (data.check == nil || data.check(data.file)) {
				return nil
			}
			for _, link := range geodataSources(data.url) {
				attempt, cancel := context.WithTimeout(ctx, 12*time.Second)
				err := fetchGeodata(attempt, client, link, data)
				cancel()
				if err == nil {
					return nil
				}
			}
			return fmt.Errorf("could not download %s data over the underlying network", data.name)
		})
	}
	return group.Wait()
}

func geodataSources(primary string) []string {
	const release = "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/"
	if !strings.HasPrefix(primary, release) {
		return []string{primary}
	}
	const cdn = "/gh/MetaCubeX/meta-rules-dat@release/"
	name := path.Base(primary)
	return []string{
		primary,
		"https://cdn.jsdelivr.net" + cdn + name,
		"https://testingcf.jsdelivr.net" + cdn + name,
	}
}

func fetchGeodata(ctx context.Context, client *http.Client, source string, data geoDataset) error {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, source, nil)
	if err != nil {
		return err
	}
	response, err := client.Do(request)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK || strings.Contains(response.Header.Get("Content-Type"), "text/html") {
		return errors.New("geodata source did not return a data file")
	}
	file, err := os.CreateTemp(filepath.Dir(data.file), ".geodata-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	const maxSize = 64 << 20
	size, err := io.Copy(file, io.LimitReader(response.Body, maxSize+1))
	closeErr := file.Close()
	if err := errors.Join(err, closeErr); err != nil {
		return err
	}
	if size == 0 || size > maxSize || (data.check != nil && !data.check(file.Name())) {
		return errors.New("invalid geodata file")
	}
	return os.Rename(file.Name(), data.file)
}
