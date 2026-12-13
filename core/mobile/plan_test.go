//go:build with_gvisor

package mobile

import (
	"encoding/json"
	"slices"
	"strings"
	"testing"

	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	_ "github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/tunnel"
)

const profile = `mode: rule
rules:
  - DOMAIN-SUFFIX,example.org,REJECT
  - MATCH,DIRECT
dns:
  enable: true
  enhanced-mode: fake-ip
  nameserver: [system://]
  default-nameserver: [system://]
`

func buildTestPlan(t *testing.T, proxy *string, tailnet *tailnetSettings) *Plan {
	t.Helper()
	input, err := json.Marshal(settings{ProxyYAML: proxy, Tailnet: tailnet})
	if err != nil {
		t.Fatal(err)
	}
	result, err := BuildPlan(string(input))
	if err != nil {
		t.Fatal(err)
	}
	return result
}

func testTailnet() *tailnetSettings {
	return &tailnetSettings{
		ControlURL:   "https://headscale.example.org",
		Hostname:     "android-test",
		Domain:       "internal.example.org",
		SubnetRoutes: []string{"192.168.80.42/24"},
	}
}

func TestModesUseOneRoutingPlan(t *testing.T) {
	yaml := profile
	for _, test := range []struct {
		name      string
		proxy     *string
		tailnet   *tailnetSettings
		fullRoute bool
	}{
		{name: "proxy", proxy: &yaml, fullRoute: true},
		{name: "tailnet", tailnet: testTailnet()},
		{name: "combined", proxy: &yaml, tailnet: testTailnet(), fullRoute: true},
	} {
		t.Run(test.name, func(t *testing.T) {
			plan := buildTestPlan(t, test.proxy, test.tailnet)
			routes := strings.Split(plan.Routes(), ",")
			if test.fullRoute != slices.Contains(routes, "0.0.0.0/0") ||
				test.fullRoute != slices.Contains(routes, "::/0") {
				t.Errorf("unexpected Android routes: %v", routes)
			}
			if !test.fullRoute &&
				(!slices.Contains(routes, "192.168.80.0/24") ||
					!slices.Contains(routes, dnsIPv4+"/32") ||
					!slices.Contains(routes, "fd7a:115c:a1e0::/48")) {
				t.Errorf("missing tailnet or DNS route: %v", routes)
			}
			if test.tailnet != nil {
				if got := plan.raw.Rule[0]; got != "IP-CIDR,100.64.0.0/10,"+tailnetProxy+",no-resolve" {
					t.Errorf("tailnet rules lost precedence: %s", got)
				}
				if name, _ := plan.raw.DNS.NameServerPolicy.Get("+.internal.example.org"); name != "ts://"+tailnetProxy {
					t.Errorf("unexpected split DNS target: %v", name)
				}
			} else if len(plan.raw.Proxy) != 0 {
				t.Errorf("proxy-only mode has a managed tailnet node: %v", plan.raw.Proxy)
			}
			if test.proxy != nil && !slices.Contains(plan.raw.Rule, "DOMAIN-SUFFIX,example.org,REJECT") {
				t.Error("profile rule lost")
			}
			C.SetHomeDir(t.TempDir())
			cfg, err := config.ParseRawConfig(plan.raw)
			if err != nil {
				t.Fatal(err)
			}
			for _, proxy := range cfg.Proxies {
				_ = proxy.Close()
			}
		})
	}
}

func TestCombinedRetainsGlobalAndDirectFallback(t *testing.T) {
	for _, mode := range []string{"global", "direct"} {
		t.Run(mode, func(t *testing.T) {
			yaml := "mode: " + mode
			plan := buildTestPlan(t, &yaml, testTailnet())
			if plan.raw.Mode != tunnel.Rule || plan.raw.Rule[len(plan.raw.Rule)-1] != "MATCH,"+strings.ToUpper(mode) {
				t.Errorf("unexpected mode or rules: %v %v", plan.raw.Mode, plan.raw.Rule)
			}
		})
	}
}

func TestTailnetRejectsDefaultRoutes(t *testing.T) {
	for _, route := range []string{"0.0.0.0/0", "::/0", "not-a-network", "::ffff:100.64.0.0/106"} {
		t.Run(route, func(t *testing.T) {
			tailnet := testTailnet()
			tailnet.SubnetRoutes = []string{route}
			input, err := json.Marshal(settings{Tailnet: tailnet})
			if err != nil {
				t.Fatal(err)
			}
			if _, err := BuildPlan(string(input)); err == nil {
				t.Error("invalid split route accepted")
			}
		})
	}
}
