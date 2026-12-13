package mobile

import (
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"net/netip"
	"net/url"
	"regexp"
	"slices"
	"sort"
	"strings"

	"github.com/metacubex/mihomo/common/orderedmap"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel"
)

const tailnetProxy = "TunnelFusion-Tailnet"

const (
	tunIPv4 = "198.19.255.249/30"
	tunIPv6 = "fdfe:dcba:9876::1/126"
	dnsIPv4 = "198.19.255.250"
	dnsIPv6 = "fdfe:dcba:9876::2"
	mtu     = 1500
)

var dnsLabel = regexp.MustCompile(`^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$`)

type tailnetSettings struct {
	ControlURL   string
	Hostname     string
	AuthKey      string
	Domain       string
	SubnetRoutes []string
}

type settings struct {
	ProxyYAML *string
	Tailnet   *tailnetSettings
}

// Plan contains settings shared by the Android VPN builder and the Go core.
type Plan struct {
	raw             *config.RawConfig
	routes          []netip.Prefix
	domains         []string
	tailnetIdentity [32]byte
}

func BuildPlan(input string) (*Plan, error) {
	var options settings
	if err := json.Unmarshal([]byte(input), &options); err != nil {
		return nil, errors.New("invalid tunnel settings")
	}
	if options.ProxyYAML == nil && options.Tailnet == nil {
		return nil, errors.New("enable proxy routing or Tailnet before starting")
	}

	raw := config.DefaultRawConfig()
	if options.ProxyYAML != nil {
		if strings.TrimSpace(*options.ProxyYAML) == "" {
			return nil, errors.New("proxy mode requires a mihomo profile")
		}
		var err error
		raw, err = config.UnmarshalRawConfig([]byte(*options.ProxyYAML))
		if err != nil {
			return nil, errors.New("invalid mihomo profile")
		}
	}
	publicIPv6 := raw.IPv6
	hardenProfile(raw)
	plan := &Plan{raw: raw}
	if options.Tailnet != nil {
		if err := plan.addTailnet(options.Tailnet); err != nil {
			return nil, err
		}
	}
	if options.ProxyYAML != nil {
		if !publicIPv6 {
			plan.limitPublicIPv6(options.Tailnet != nil)
		}
		plan.routes = []netip.Prefix{
			netip.MustParsePrefix("0.0.0.0/0"),
			netip.MustParsePrefix("::/0"),
		}
	} else {
		plan.routes = append(plan.routes,
			netip.MustParsePrefix(dnsIPv4+"/32"),
			netip.MustParsePrefix(dnsIPv6+"/128"),
		)
	}
	sort.Slice(plan.routes, func(i, j int) bool { return plan.routes[i].String() < plan.routes[j].String() })
	return plan, nil
}

func hardenProfile(raw *config.RawConfig) {
	raw.Tun = config.RawTun{}
	raw.Tunnels = nil
	raw.Listeners = nil
	raw.IPTables = config.RawIPTables{}
	raw.NTP = config.RawNTP{}
	raw.ExternalUI = ""
	raw.ExternalUIURL = ""
	raw.GeoAutoUpdate = false
	raw.DNS.Listen = ""
	if !raw.DNS.Enable {
		raw.DNS.Enable = true
		raw.DNS.EnhancedMode = C.DNSMapping
		raw.DNS.NameServer = []string{"system://"}
		raw.DNS.DefaultNameserver = []string{"system://"}
		raw.DNS.ProxyServerNameserver = []string{"system://"}
	}
}

func (plan *Plan) addTailnet(options *tailnetSettings) error {
	control, err := url.Parse(options.ControlURL)
	if err != nil || control.Scheme != "https" || control.Hostname() == "" ||
		control.User != nil || control.RawQuery != "" || control.Fragment != "" {
		return errors.New("Tailnet requires an HTTPS coordination server URL")
	}
	if !dnsLabel.MatchString(options.Hostname) {
		return errors.New("Tailnet device name must be a lowercase DNS label")
	}
	domain := strings.ToLower(strings.TrimSuffix(options.Domain, "."))
	if domain != "" && !validDomain(domain) {
		return errors.New("invalid Tailnet DNS suffix")
	}
	routes := []netip.Prefix{
		netip.MustParsePrefix("100.64.0.0/10"),
		netip.MustParsePrefix("fd7a:115c:a1e0::/48"),
	}
	for _, cidr := range options.SubnetRoutes {
		route, err := netip.ParsePrefix(cidr)
		if err != nil || route.Bits() == 0 || route.Addr().Is4In6() {
			return errors.New("Tailnet subnet routes must be IPv4 or IPv6 prefixes with a nonzero prefix length")
		}
		route = route.Masked()
		if !slices.Contains(routes, route) {
			routes = append(routes, route)
		}
	}
	raw := plan.raw
	raw.IPv6 = true
	raw.DNS.IPv6 = true
	identity, _ := json.Marshal(options)
	plan.tailnetIdentity = sha256.Sum256(identity)
	for _, nodes := range [][]map[string]any{raw.Proxy, raw.ProxyGroup} {
		for _, node := range nodes {
			if node["name"] == tailnetProxy {
				return fmt.Errorf("the name %q is reserved for the managed Tailnet", tailnetProxy)
			}
		}
	}
	raw.Proxy = append(raw.Proxy, map[string]any{
		"name": tailnetProxy, "type": "tailscale", "control-url": options.ControlURL,
		"hostname": options.Hostname, "auth-key": options.AuthKey,
		"state-dir": tailnetStateDir(control.String(), options.Hostname),
		"udp":       true, "accept-routes": len(options.SubnetRoutes) != 0,
	})
	rules := make([]string, 0, len(routes)+1)
	for _, route := range routes {
		ruleType := "IP-CIDR"
		if route.Addr().Is6() {
			ruleType = "IP-CIDR6"
		}
		rules = append(rules, ruleType+","+route.String()+","+tailnetProxy+",no-resolve")
	}
	pinControlHostDNS(&raw.DNS, control.Hostname())
	if domain != "" {
		rules = append(rules, "DOMAIN-SUFFIX,"+domain+","+tailnetProxy)
		plan.domains = []string{domain}
		raw.Sniffer.SkipDomain = append(raw.Sniffer.SkipDomain, "+."+domain)
		addTailnetDNS(&raw.DNS, domain)
	}
	prependRules(raw, rules...)
	for _, route := range routes {
		raw.Sniffer.SkipDstAddress = append(raw.Sniffer.SkipDstAddress, route.String())
	}
	plan.routes = routes
	return nil
}

func tailnetStateDir(server, host string) string {
	sum := sha256.Sum256([]byte(server + "\x00" + host))
	return fmt.Sprintf("tailnet/%x", sum[:])
}

func validDomain(domain string) bool {
	if len(domain) > 253 || !strings.Contains(domain, ".") {
		return false
	}
	for _, label := range strings.Split(domain, ".") {
		if !dnsLabel.MatchString(label) {
			return false
		}
	}
	return true
}

func pinControlHostDNS(dns *config.RawDNS, controlHost string) {
	if _, err := netip.ParseAddr(controlHost); err == nil {
		return
	}
	if len(dns.ProxyServerNameserver) == 0 {
		dns.ProxyServerNameserver = []string{"system://"}
	}
	if dns.ProxyServerNameserverPolicy == nil {
		dns.ProxyServerNameserverPolicy = orderedmap.New[string, any]()
	}
	dns.ProxyServerNameserverPolicy.Set(strings.ToLower(controlHost), "system://")
}

func addTailnetDNS(dns *config.RawDNS, domain string) {
	if dns.NameServerPolicy == nil {
		dns.NameServerPolicy = orderedmap.New[string, any]()
	}
	dns.NameServerPolicy.Set("+."+domain, "ts://"+tailnetProxy)
	if dns.EnhancedMode != C.DNSFakeIP {
		return
	}
	switch dns.FakeIPFilterMode {
	case C.FilterBlackList:
		dns.FakeIPFilter = append(dns.FakeIPFilter, "+."+domain)
	case C.FilterRule:
		dns.FakeIPFilter = append([]string{"DOMAIN-SUFFIX," + domain + ",real-ip"}, dns.FakeIPFilter...)
	case C.FilterWhiteList:
		dns.EnhancedMode = C.DNSMapping
	}
}

func prependRules(raw *config.RawConfig, rules ...string) {
	switch raw.Mode {
	case tunnel.Global:
		raw.Rule = []string{"MATCH,GLOBAL"}
	case tunnel.Direct:
		raw.Rule = []string{"MATCH,DIRECT"}
	}
	raw.Mode = tunnel.Rule
	raw.Rule = append(rules, raw.Rule...)
}

func (plan *Plan) limitPublicIPv6(keepTailnet bool) {
	const rejectPublic = "IP-CIDR6,::/0,REJECT,no-resolve"
	raw := plan.raw
	if !keepTailnet {
		prependRules(raw, rejectPublic)
		return
	}
	// Keep ::/0 in Android so IPv6 cannot bypass proxy policy when disabled.
	index := len(plan.routes) + len(plan.domains)
	raw.Rule = slices.Insert(raw.Rule, index, rejectPublic)
	raw.DNS.FakeIPRange6 = ""
}

func supportsHotReload(raw *config.RawConfig, hasManagedTailnet bool) bool {
	if len(raw.ProxyProvider) > 0 {
		return false
	}
	for _, proxy := range raw.Proxy {
		kind, _ := proxy["type"].(string)
		switch strings.ToLower(kind) {
		case "tailscale", "easytier":
			if !hasManagedTailnet || proxy["name"] != tailnetProxy {
				return false
			}
		}
	}
	if !hasManagedTailnet {
		return true
	}
	for _, group := range raw.ProxyGroup {
		for _, key := range []string{"include-all", "include-all-proxies"} {
			if enabled, _ := group[key].(bool); enabled {
				return false
			}
		}
		if entries, ok := group["proxies"].([]any); ok {
			for _, entry := range entries {
				if entry == tailnetProxy {
					return false
				}
			}
		}
	}
	return true
}

func (plan *Plan) reloadConfig() (*config.RawConfig, bool) {
	if plan.tailnetIdentity == [32]byte{} {
		return plan.raw, false
	}
	raw := *plan.raw
	raw.Proxy = slices.Clone(raw.Proxy)
	for i, proxy := range raw.Proxy {
		if proxy["name"] == tailnetProxy {
			// Keep the live tsnet node and DNS registration through a candidate parse.
			raw.Proxy[i] = map[string]any{"name": tailnetProxy, "type": "direct", "udp": true}
			return &raw, true
		}
	}
	return &raw, false
}

func (plan *Plan) InterfaceSignature() string {
	return plan.Routes() + "|" + plan.SearchDomains()
}

func (plan *Plan) Routes() string {
	routes := make([]string, 0, len(plan.routes))
	for _, route := range plan.routes {
		routes = append(routes, route.String())
	}
	return strings.Join(routes, ",")
}

func (plan *Plan) SearchDomains() string {
	return strings.Join(plan.domains, ",")
}

func (plan *Plan) Address4() string    { return tunIPv4 }
func (plan *Plan) Address6() string    { return tunIPv6 }
func (plan *Plan) NameServer4() string { return dnsIPv4 }
func (plan *Plan) NameServer6() string { return dnsIPv6 }
func (plan *Plan) MTU() int            { return mtu }
