package mobile

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"slices"
	"strings"
	"sync/atomic"
	"time"

	"github.com/metacubex/mihomo/component/iface"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/dns"
	"github.com/metacubex/tailscale/net/netmon"
	D "github.com/miekg/dns"
)

const systemDNSName = "\x00tunnelfusion-system-dns"

type networkSnapshot struct {
	ifName  string
	gateway string
	servers []string
}

var physicalNetwork atomic.Pointer[networkSnapshot]

func UpdateNetwork(ifName, gateway, systemDNS string) {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()
	if listener != nil {
		updateNetwork(ifName, gateway, systemDNS)
	}
}

func updateNetwork(ifName, gateway, systemDNS string) {
	snapshot := &networkSnapshot{ifName: ifName, gateway: gateway}
	for _, server := range strings.Split(systemDNS, ",") {
		if address, err := netip.ParseAddr(strings.TrimSpace(server)); err == nil {
			endpoint := net.JoinHostPort(address.String(), "53")
			if !slices.Contains(snapshot.servers, endpoint) {
				snapshot.servers = append(snapshot.servers, endpoint)
			}
		}
	}
	old := physicalNetwork.Load()
	if old != nil && old.ifName == ifName && old.gateway == gateway && slices.Equal(old.servers, snapshot.servers) {
		return
	}
	physicalNetwork.Store(snapshot)
	iface.FlushCache()
	netmon.UpdateLastKnownDefaultRouteInterface(ifName)
	netmon.UpdateLastKnownDefaultGateway(gateway)
	dns.FlushCacheWithDefaultResolver()
	if activeTailnet != nil {
		activeTailnet.notifyNetworkChange()
	}
}

func init() {
	client := protectedSystemDNS{}
	dns.RegisterTailscaleDnsClient(systemDNSName, client)
	resolver.SystemResolver = dns.NewResolverFromClient(client)
}

func replaceSystemResolvers(cfg *config.DNS) {
	// Use the upstream custom DNS client registry without mutating its shared systemResolver slice.
	for _, list := range [][]dns.NameServer{
		cfg.NameServer, cfg.DefaultNameserver, cfg.Fallback, cfg.ProxyServerNameserver, cfg.DirectNameServer,
	} {
		replaceSystemNameservers(list)
	}
	for _, list := range [][]dns.Policy{cfg.NameServerPolicy, cfg.ProxyServerPolicy} {
		for _, policy := range list {
			replaceSystemNameservers(policy.NameServers)
		}
	}
}

func replaceSystemNameservers(servers []dns.NameServer) {
	for i := range servers {
		if servers[i].Net == "system" {
			servers[i].Net, servers[i].Addr = "tailscale", systemDNSName
		}
	}
}

type protectedSystemDNS struct{}

func (protectedSystemDNS) Address() string  { return "system://" }
func (protectedSystemDNS) ResetConnection() {}

func (protectedSystemDNS) ExchangeContext(ctx context.Context, message *D.Msg) (*D.Msg, error) {
	snapshot := physicalNetwork.Load()
	if snapshot == nil || len(snapshot.servers) == 0 {
		return nil, errors.New("no DNS server on the underlying network")
	}
	dialer := &net.Dialer{Control: protectSocket}
	var lastErr error
	for _, server := range snapshot.servers {
		queryCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
		udp := &D.Client{Net: "udp", Dialer: dialer}
		response, _, err := udp.ExchangeContext(queryCtx, message.Copy(), server)
		if err == nil && response.Truncated {
			tcp := &D.Client{Net: "tcp", Dialer: dialer}
			response, _, err = tcp.ExchangeContext(queryCtx, message.Copy(), server)
		}
		cancel()
		if err == nil {
			return response, nil
		}
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		lastErr = err
	}
	return nil, lastErr
}
