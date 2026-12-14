//go:build with_gvisor

package mobile

import (
	"context"
	"encoding/json"
	"net"
	"slices"
	"strings"
	"testing"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/dns"
	_ "github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/tunnel"
	D "github.com/miekg/dns"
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
				if len(plan.raw.Proxy) != 0 || strings.Contains(strings.Join(plan.raw.Rule, ","), tailnetProxy) {
					t.Fatal("managed Tailnet leaked into the candidate parser")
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
			cfg, err := plan.parse()
			if err != nil {
				t.Fatal(err)
			}
			if test.tailnet != nil && (cfg.Rules[0].Adapter() != tailnetProxy ||
				cfg.Rules[0].Payload() != "100.64.0.0/10") {
				t.Fatal("managed Tailnet rules must be first after parsing")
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

func TestControlHostPinnedWithoutDNSSuffix(t *testing.T) {
	tailnet := testTailnet()
	tailnet.Domain = ""
	yaml := `dns:
  enable: true
  nameserver: [system://]
  proxy-server-nameserver: ['tls://9.9.9.9']
  proxy-server-nameserver-policy:
    '+.example.org': 'tls://9.9.9.9'
`
	plan := buildTestPlan(t, &yaml, tailnet)
	policy := plan.raw.DNS.ProxyServerNameserverPolicy
	if got, _ := policy.Get("headscale.example.org"); got != "system://" {
		t.Errorf("coordinator DNS target = %v", got)
	}
	if got, _ := policy.Get("+.example.org"); got != "tls://9.9.9.9" {
		t.Errorf("unrelated DNS policy changed: %v", got)
	}
	if plan.SearchDomains() != "" {
		t.Error("coordinator DNS unexpectedly added a search domain")
	}
}

func TestIPv4OnlyProxyDoesNotBypassVPNWithIPv6(t *testing.T) {
	yaml := "ipv6: false\nmode: direct"
	for _, tailnet := range []*tailnetSettings{nil, testTailnet()} {
		plan := buildTestPlan(t, &yaml, tailnet)
		if !slices.Contains(strings.Split(plan.Routes(), ","), "::/0") {
			t.Fatal("an IPv4-only profile left public IPv6 outside the VPN")
		}
		const reject = "IP-CIDR6,::/0,REJECT,no-resolve"
		rejectedAt := slices.Index(plan.raw.Rule, reject)
		if rejectedAt < 0 || plan.raw.Rule[len(plan.raw.Rule)-1] != "MATCH,DIRECT" {
			t.Fatalf("missing IPv6 rejection before direct fallback: %v", plan.raw.Rule)
		}
		if tailnet == nil && plan.raw.IPv6 {
			t.Fatal("proxy-only mode enabled IPv6 against the profile setting")
		}
		if tailnet != nil {
			cfg, err := plan.parse()
			if err != nil {
				t.Fatal(err)
			}
			rules := cfg.Rules
			if rules[1].Adapter() != tailnetProxy || rules[1].Payload() != "fd7a:115c:a1e0::/48" ||
				rules[len(rules)-2].Adapter() != "REJECT" || !plan.raw.DNS.IPv6 {
				t.Fatal("Tailnet IPv6 must precede the rejection of public IPv6")
			}
		}
	}
}

func TestManagedTailnetNeverEntersCandidatePools(t *testing.T) {
	C.SetHomeDir(t.TempDir())
	yaml := `proxies:
  - {name: node, type: direct}
proxy-groups:
  - {name: All, type: select, include-all: true}
  - {name: Proxies, type: select, include-all-proxies: true}
rules: ["MATCH,All"]
`
	plan := buildTestPlan(t, &yaml, testTailnet())
	if !supportsHotReload(plan.raw) {
		t.Fatal("automatic groups no longer require a cold restart")
	}
	cfg, err := plan.parse()
	if err != nil {
		t.Fatal(err)
	}
	if cfg.Proxies[tailnetProxy] != nil {
		t.Fatal("candidate parsed a managed outbound")
	}
	for _, name := range []string{"GLOBAL", "All", "Proxies"} {
		group := cfg.Proxies[name].Adapter().(outboundgroup.ProxyGroup)
		for _, member := range group.Proxies() {
			if member.Name() == tailnetProxy {
				t.Errorf("managed outbound in %s", name)
			}
		}
	}
}

func TestReservedTargetRejectedEvenWithDirectMode(t *testing.T) {
	for _, yaml := range []string{
		"mode: direct\nrules: ['MATCH,TunnelFusion-Tailnet']",
		"proxy-groups: [{name: x,type: select,proxies: [TunnelFusion-Tailnet]}]",
	} {
		payload, err := json.Marshal(settings{ProxyYAML: &yaml, Tailnet: testTailnet()})
		if err != nil {
			t.Fatal(err)
		}
		if _, err := BuildPlan(string(payload)); err == nil {
			t.Fatal("an explicit reference to the reserved outbound was accepted")
		}
	}
}

func TestSelectionsFollowProfileIdentity(t *testing.T) {
	yaml := `proxies: [{name: node, type: direct}]
proxy-groups: [{name: Same, type: select, proxies: [DIRECT, node]}]
rules: ["MATCH,Same"]
`
	old := buildTestPlan(t, &yaml, nil)
	old.profileID = "profile-a"
	cfg, err := old.parse()
	if err != nil {
		t.Fatal(err)
	}
	restoreSelections(cfg, map[string]string{"Same": "node"})
	if got := selectionsFor(&Plan{profileID: "profile-a"}, old, cfg)["Same"]; got != "node" {
		t.Errorf("same profile forgot selection: %q", got)
	}
	if got := selectionsFor(&Plan{profileID: "profile-b"}, old, cfg)["Same"]; got != "" {
		t.Errorf("cross profile selection leaked: %q", got)
	}
	if got := selectionsFor(&Plan{profileID: "profile-b", selectedProxies: map[string]string{"Same": "DIRECT"}}, old, cfg)["Same"]; got != "DIRECT" {
		t.Errorf("target profile selection not carried: %q", got)
	}
}

func TestTailnetIdentityDoesNotChangePhysicalTopology(t *testing.T) {
	old := buildTestPlan(t, nil, testTailnet())
	settings := testTailnet()
	settings.AuthKey = "replacement"
	next := buildTestPlan(t, nil, settings)
	if old.tailnetIdentity == next.tailnetIdentity || old.InterfaceSignature() != next.InterfaceSignature() {
		t.Fatal("an identity change must not change the TUN signature")
	}
	if old.stateDir != next.stateDir {
		t.Fatal("same server and hostname must retain their state directory")
	}
}

type testTailnetDNS struct{}

func (testTailnetDNS) Address() string  { return "test-tailnet" }
func (testTailnetDNS) ResetConnection() {}
func (testTailnetDNS) ExchangeContext(_ context.Context, query *D.Msg) (*D.Msg, error) {
	reply := new(D.Msg).SetReply(query)
	reply.Answer = []D.RR{&D.A{
		Hdr: D.RR_Header{Name: query.Question[0].Name, Rrtype: D.TypeA, Class: D.ClassINET},
		A:   net.ParseIP("100.64.0.25").To4(),
	}}
	return reply, nil
}

func TestFailedCandidateLeavesLiveDNSRegistered(t *testing.T) {
	unregister := dns.RegisterTailscaleDnsClient(tailnetProxy, testTailnetDNS{})
	defer unregister()
	yaml := `rules: ["MATCH,missing"]`
	plan := buildTestPlan(t, &yaml, testTailnet())
	if _, err := plan.parse(); err == nil {
		t.Fatal("invalid candidate was accepted")
	}
	res := dns.NewResolver(dns.Config{Main: []dns.NameServer{{Net: "tailscale", Addr: tailnetProxy}}})
	query := new(D.Msg).SetQuestion("node.internal.example.org.", D.TypeA)
	answer, err := res.ExchangeContext(context.Background(), query)
	if err != nil || len(answer.Answer) != 1 || answer.Answer[0].(*D.A).A.String() != "100.64.0.25" {
		t.Fatalf("live DNS registration was replaced: answer=%v, err=%v", answer, err)
	}
}
