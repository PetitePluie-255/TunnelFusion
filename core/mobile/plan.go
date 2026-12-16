package mobile

import (
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"net/netip"
	"net/url"
	"regexp"
	"slices"
	"sort"
	"strconv"
	"strings"
	"unicode"

	"github.com/metacubex/mihomo/common/orderedmap"
	"github.com/metacubex/mihomo/common/yaml"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/rules"
	RC "github.com/metacubex/mihomo/rules/common"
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
	Inbound      inboundSettings
}

type settings struct {
	ProxyYAML       *string
	Tailnet         *tailnetSettings
	ProfileID       string
	SelectedProxies map[string]string
	RoutingMode     string
	MTU             int
}

// Plan contains settings shared by the Android VPN builder and the Go core.
type Plan struct {
	raw             *config.RawConfig
	routes          []netip.Prefix
	domains         []string
	stateDir        string
	tailnetIdentity [32]byte
	coreSignature   [32]byte
	inbound         *inboundPolicy
	tailnet         *tailnetSettings
	tailnetRoutes   []netip.Prefix
	profileID       string
	selectedProxies map[string]string
	routingMode     tunnel.TunnelMode
	mtu             int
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
		var err error
		raw, err = readProxyProfile(*options.ProxyYAML)
		if err != nil {
			return nil, err
		}
	}
	if err := checkReservedOutbound(raw); err != nil {
		return nil, err
	}
	switch options.RoutingMode {
	case "", "follow_profile":
	case "rule":
		raw.Mode = tunnel.Rule
	case "global":
		raw.Mode = tunnel.Global
	case "direct":
		raw.Mode = tunnel.Direct
	default:
		return nil, errors.New("invalid proxy routing mode")
	}
	if options.MTU == 0 {
		options.MTU = mtu
	}
	if options.MTU < 1280 || options.MTU > 9000 {
		return nil, errors.New("VPN MTU must be between 1280 and 9000")
	}
	publicIPv6 := raw.IPv6
	hardenProfile(raw)
	plan := &Plan{
		raw: raw, profileID: options.ProfileID, selectedProxies: options.SelectedProxies,
		routingMode: raw.Mode, mtu: options.MTU,
	}
	if options.Tailnet != nil {
		if err := plan.addTailnet(options.Tailnet); err != nil {
			return nil, err
		}
	}
	signature, _ := json.Marshal(struct {
		ProxyYAML       *string
		ProfileID       string
		RoutingMode     string
		MTU             int
		TailnetIdentity [32]byte
	}{options.ProxyYAML, options.ProfileID, options.RoutingMode, options.MTU, plan.tailnetIdentity})
	plan.coreSignature = sha256.Sum256(signature)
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
	raw.Profile.StoreSelected = false
	if !raw.DNS.Enable {
		raw.DNS.Enable = true
		raw.DNS.EnhancedMode = C.DNSMapping
		raw.DNS.NameServer = []string{"system://"}
		raw.DNS.DefaultNameserver = []string{"system://"}
		raw.DNS.ProxyServerNameserver = []string{"system://"}
	}
}

func readProxyProfile(profile string) (*config.RawConfig, error) {
	if strings.TrimSpace(profile) == "" {
		return nil, errors.New("proxy profile is empty")
	}
	raw, err := config.UnmarshalRawConfig([]byte(profile))
	if err != nil {
		return nil, errors.New("invalid mihomo YAML profile")
	}
	return raw, nil
}

func ValidateProxyProfile(profile string) error {
	var document map[string]any
	if err := yaml.Unmarshal([]byte(profile), &document); err != nil || document == nil {
		return errors.New("proxy YAML must be a configuration mapping")
	}
	_, err := readProxyProfile(profile)
	return err
}

func (plan *Plan) addTailnet(options *tailnetSettings) error {
	fields, control, domain, routes := validateTailnet(options)
	for _, field := range []string{"controlUrl", "hostname", "dnsSuffix", "authKey", "subnetRoutes", "inbound"} {
		if issue := fields[field]; issue != "" {
			return errors.New(issue)
		}
	}
	raw := plan.raw
	raw.IPv6 = true
	raw.DNS.IPv6 = true
	identity, _ := json.Marshal(struct {
		ControlURL, Hostname, AuthKey, Domain string
		SubnetRoutes                          []string
	}{options.ControlURL, options.Hostname, options.AuthKey, options.Domain, options.SubnetRoutes})
	plan.inbound, _ = parseInbound(options.Inbound)
	plan.tailnetIdentity = sha256.Sum256(identity)
	plan.stateDir = tailnetStateDir(control.String(), options.Hostname)
	plan.tailnet = options
	plan.tailnetRoutes = routes
	pinControlHostDNS(&raw.DNS, control.Hostname())
	if domain != "" {
		plan.domains = []string{domain}
		raw.Sniffer.SkipDomain = append(raw.Sniffer.SkipDomain, "+."+domain)
		addTailnetDNS(&raw.DNS, domain)
	}
	prependRules(raw)
	for _, route := range routes {
		raw.Sniffer.SkipDstAddress = append(raw.Sniffer.SkipDstAddress, route.String())
	}
	plan.routes = routes
	return nil
}

func ValidateTailnetConfig(input string) (string, error) {
	var options tailnetSettings
	if err := json.Unmarshal([]byte(input), &options); err != nil {
		return "", errors.New("invalid Tailnet settings")
	}
	fields, _, _, _ := validateTailnet(&options)
	result, err := json.Marshal(fields)
	return string(result), err
}

func validateIdentity(server, host string) (map[string]string, *url.URL) {
	fields := make(map[string]string)
	control, err := url.Parse(server)
	if err != nil || control.Scheme != "https" || control.Hostname() == "" ||
		control.User != nil || strings.HasSuffix(control.Host, ":") || control.ForceQuery || control.RawQuery != "" || strings.Contains(server, "#") ||
		(strings.Contains(control.Hostname(), ":") && !isIP(control.Hostname())) ||
		(!isIP(control.Hostname()) && !validHostname(strings.ToLower(strings.TrimSuffix(control.Hostname(), ".")))) {
		fields["controlUrl"] = "invalid HTTPS coordination server URL"
	}
	if control != nil && control.Port() != "" {
		port, portErr := strconv.Atoi(control.Port())
		if portErr != nil || port < 1 || port > 65535 {
			fields["controlUrl"] = "invalid HTTPS coordination server URL"
		}
	}
	if !dnsLabel.MatchString(host) {
		fields["hostname"] = "device name must be a lowercase DNS label"
	}
	return fields, control
}

func isIP(host string) bool {
	_, err := netip.ParseAddr(host)
	return err == nil
}

func validateTailnet(options *tailnetSettings) (map[string]string, *url.URL, string, []netip.Prefix) {
	fields, control := validateIdentity(options.ControlURL, options.Hostname)
	if _, err := parseInbound(options.Inbound); err != nil {
		fields["inbound"] = err.Error()
	}
	domain := strings.ToLower(strings.TrimSuffix(options.Domain, "."))
	if options.Domain != "" && (!strings.Contains(domain, ".") || !validHostname(domain)) {
		fields["dnsSuffix"] = "invalid MagicDNS suffix"
	}
	if strings.IndexFunc(options.AuthKey, unicode.IsSpace) >= 0 {
		fields["authKey"] = "pre-auth key contains whitespace"
	}
	routes := []netip.Prefix{
		netip.MustParsePrefix("100.64.0.0/10"),
		netip.MustParsePrefix("fd7a:115c:a1e0::/48"),
	}
	for _, cidr := range options.SubnetRoutes {
		route, err := netip.ParsePrefix(cidr)
		if err != nil || route.Bits() == 0 || route.Addr().Is4In6() {
			fields["subnetRoutes"] = "subnet routes must be non-default IPv4 or IPv6 prefixes"
			continue
		}
		route = route.Masked()
		if !slices.Contains(routes, route) {
			routes = append(routes, route)
		}
	}
	return fields, control, domain, routes
}

func tailnetStateDir(server, host string) string {
	sum := sha256.Sum256([]byte(server + "\x00" + host))
	return fmt.Sprintf("tailnet/%x", sum[:])
}

func validHostname(domain string) bool {
	if len(domain) > 253 {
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
	prependRules(plan.raw, "IP-CIDR6,::/0,REJECT,no-resolve")
	if keepTailnet {
		plan.raw.DNS.FakeIPRange6 = ""
	}
}

func checkReservedOutbound(raw *config.RawConfig) error {
	rejected := fmt.Errorf("the name %q is reserved for the managed Tailnet", tailnetProxy)
	for _, nodes := range [][]map[string]any{raw.Proxy, raw.ProxyGroup} {
		for _, node := range nodes {
			for _, key := range []string{"name", "dialer-proxy", "empty-fallback"} {
				if node[key] == tailnetProxy {
					return rejected
				}
			}
			if names, ok := node["proxies"].([]any); ok {
				for _, name := range names {
					if name == tailnetProxy {
						return rejected
					}
				}
			}
		}
	}
	for _, rs := range append([][]string{raw.Rule}, slices.Collect(maps.Values(raw.SubRules))...) {
		for _, line := range rs {
			_, _, target, _ := RC.ParseRulePayload(line, true)
			if target == tailnetProxy {
				return rejected
			}
		}
	}
	return nil
}

func supportsHotReload(raw *config.RawConfig) bool {
	if len(raw.ProxyProvider) > 0 {
		return false
	}
	for _, proxy := range raw.Proxy {
		kind, _ := proxy["type"].(string)
		switch strings.ToLower(kind) {
		case "tailscale", "easytier":
			return false
		}
	}
	return true
}

func (plan *Plan) parse() (*config.Config, error) {
	raw := *plan.raw
	cfg, err := config.ParseRawConfig(&raw)
	if err != nil {
		return nil, err
	}
	var added []C.Rule
	for _, route := range plan.tailnetRoutes {
		kind := "IP-CIDR"
		if route.Addr().Is6() {
			kind = "IP-CIDR6"
		}
		rule, err := rules.ParseRule(kind, route.String(), tailnetProxy, []string{"no-resolve"}, cfg.SubRules)
		if err != nil {
			return nil, err
		}
		added = append(added, rule)
	}
	for _, domain := range plan.domains {
		rule, err := rules.ParseRule("DOMAIN-SUFFIX", domain, tailnetProxy, nil, cfg.SubRules)
		if err != nil {
			return nil, err
		}
		added = append(added, rule)
	}
	cfg.Rules = append(added, cfg.Rules...)
	return cfg, nil
}

func (plan *Plan) InterfaceSignature() string {
	return plan.Routes() + "|" + plan.SearchDomains() + "|" + strconv.Itoa(plan.MTU())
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
func (plan *Plan) MTU() int            { return plan.mtu }
