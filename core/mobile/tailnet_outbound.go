package mobile

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"net/url"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/metacubex/mihomo/adapter/outbound"
	N "github.com/metacubex/mihomo/common/net"
	"github.com/metacubex/mihomo/component/ca"
	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/dns"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/tailscale/client/local"
	"github.com/metacubex/tailscale/ipn"
	"github.com/metacubex/tailscale/ipn/ipnstate"
	"github.com/metacubex/tailscale/tailcfg"
	"github.com/metacubex/tailscale/tsnet"
	D "github.com/miekg/dns"
)

type managedTailnet struct {
	*outbound.Base
	server        *tsnet.Server
	dnsResolver   *dns.Resolver
	acceptRoutes  bool
	ctx           context.Context
	cancel        context.CancelFunc
	startOnce     sync.Once
	closeOnce     sync.Once
	ready         chan struct{}
	running       chan struct{}
	runningAt     time.Time
	coldStreams   chan struct{}
	startErr      error
	closeErr      error
	serverStarted bool
	unregisterDNS func()
	discoveryMu   sync.Mutex
	discovery     map[netip.Addr]time.Time
	inbound       tailnetInbound
}

func newManagedTailnet(plan *Plan) *managedTailnet {
	options := plan.tailnet
	ctx, cancel := context.WithCancel(context.Background())
	node := &managedTailnet{
		Base: outbound.NewBase(outbound.BaseOption{
			Name: tailnetProxy, Addr: options.ControlURL, Type: C.Tailscale, UDP: true,
		}),
		ctx: ctx, cancel: cancel, ready: make(chan struct{}), running: make(chan struct{}),
		acceptRoutes: len(options.SubnetRoutes) != 0, discovery: make(map[netip.Addr]time.Time),
		coldStreams: make(chan struct{}, 32),
	}
	physical := dialer.NewDialer(node.DialOptions()...)
	node.server = &tsnet.Server{
		Dir: C.Path.Resolve(plan.stateDir), Hostname: options.Hostname,
		AuthKey: options.AuthKey, ControlURL: options.ControlURL,
		SystemDialer: physical.DialContext,
		SystemPacketListener: func(ctx context.Context, network, address string) (net.PacketConn, error) {
			endpoint, _ := netip.ParseAddrPort(address)
			return physical.ListenPacket(ctx, network, address, endpoint)
		},
		LookupHook: func(ctx context.Context, host string) ([]netip.Addr, error) {
			return resolver.LookupIPWithResolver(ctx, host, resolver.SystemResolver)
		},
		UserLogf: func(string, ...any) {
			// tsnet user logs can contain single-use enrollment URLs.
			log.Debugln("[Tailscale] Coordination event")
		},
		Logf: func(string, ...any) {},
	}
	node.inbound.slots = make(chan struct{}, inboundLimit)
	node.inbound.setInbound(plan.inbound)
	node.server.RegisterFallbackTCPHandler(node.fallbackTCP)
	node.server.RegisterFallbackUDPHandler(node.fallbackUDP)
	transport := tailnetDNS{node}
	node.dnsResolver = dns.NewResolverFromClient(transport)
	node.unregisterDNS = dns.RegisterTailscaleDnsClient(tailnetProxy, transport)
	return node
}

func (t *managedTailnet) startAsync() {
	t.startOnce.Do(func() { go t.start() })
}

func (t *managedTailnet) start() {
	defer close(t.ready)
	if t.ctx.Err() != nil {
		return
	}
	t.server.ExtraRootCAs = ca.GetCertPool()
	if err := t.server.Start(); err != nil {
		t.startErr = err
		log.Warnln("[Tailscale] Unable to start managed node")
		return
	}
	t.serverStarted = true
	client, err := t.server.LocalClient()
	if err == nil {
		ctx, cancel := context.WithTimeout(t.ctx, 10*time.Second)
		defer cancel()
		_, err = client.EditPrefs(ctx, &ipn.MaskedPrefs{
			Prefs: ipn.Prefs{RouteAll: t.acceptRoutes}, RouteAllSet: true,
		})
	}
	t.startErr = err
	if err != nil && t.ctx.Err() == nil {
		log.Warnln("[Tailscale] Unable to apply subnet route preferences")
	}
	if err == nil {
		go t.watchRunning(client)
	}
}

func (t *managedTailnet) watchRunning(client *local.Client) {
	watcher, err := client.WatchIPNBus(t.ctx, ipn.NotifyInitialState)
	if err != nil {
		return
	}
	defer watcher.Close()
	for {
		notification, err := watcher.Next()
		if err != nil {
			return
		}
		if notification.State != nil && *notification.State == ipn.Running {
			t.runningAt = time.Now()
			close(t.running)
			return
		}
	}
}

func (t *managedTailnet) waitRunning(ctx context.Context) error {
	if err := t.waitReady(ctx); err != nil {
		return err
	}
	select {
	case <-t.running:
		return t.ctx.Err()
	case <-ctx.Done():
		return ctx.Err()
	case <-t.ctx.Done():
		return t.ctx.Err()
	}
}

func (t *managedTailnet) discoverPeer(ip netip.Addr) {
	t.discoveryMu.Lock()
	now := time.Now()
	if now.Before(t.discovery[ip]) {
		t.discoveryMu.Unlock()
		return
	}
	if len(t.discovery) >= 64 {
		for addr, until := range t.discovery {
			if !now.Before(until) {
				delete(t.discovery, addr)
			}
		}
		if len(t.discovery) >= 64 {
			t.discoveryMu.Unlock()
			return
		}
	}
	t.discovery[ip] = now.Add(15 * time.Second)
	t.discoveryMu.Unlock()
	go func() {
		ctx, cancel := context.WithTimeout(t.ctx, 3*time.Second)
		defer cancel()
		if client, err := t.localClient(ctx); err == nil {
			_, _ = client.Ping(ctx, ip, tailcfg.PingDisco)
		}
	}()
}

func (t *managedTailnet) waitReady(ctx context.Context) error {
	select {
	case <-t.ready:
		if err := t.ctx.Err(); err != nil {
			return err
		}
		return t.startErr
	case <-ctx.Done():
		return ctx.Err()
	case <-t.ctx.Done():
		return t.ctx.Err()
	}
}

func (t *managedTailnet) localClient(ctx context.Context) (*local.Client, error) {
	if err := t.waitReady(ctx); err != nil {
		return nil, err
	}
	return t.server.LocalClient()
}

func (t *managedTailnet) Close() error {
	t.closeOnce.Do(func() {
		t.cancel()
		t.inbound.setInbound(nil)
		t.unregisterDNS()
		t.startOnce.Do(func() { close(t.ready) })
		<-t.ready
		if t.serverStarted {
			t.closeErr = t.server.Close()
		}
	})
	return t.closeErr
}

func (t *managedTailnet) notifyNetworkChange() {
	select {
	case <-t.ready:
		if t.serverStarted && t.ctx.Err() == nil {
			t.discoveryMu.Lock()
			clear(t.discovery)
			t.discoveryMu.Unlock()
			if monitor, ok := t.server.Sys().NetMon.GetOK(); ok {
				monitor.InjectEvent()
			}
		}
	default:
	}
}

func (t *managedTailnet) DialContext(ctx context.Context, metadata *C.Metadata) (C.Conn, error) {
	address := metadata.RemoteAddress()
	if t.shouldWaitForColdPath() {
		select {
		case t.coldStreams <- struct{}{}:
			return t.connectColdStream(address), nil
		default:
		}
	}
	conn, err := t.dialTCP(ctx, address)
	if err != nil {
		return nil, err
	}
	return outbound.NewConn(conn, t), nil
}

func (t *managedTailnet) shouldWaitForColdPath() bool {
	select {
	case <-t.running:
		return time.Since(t.runningAt) < 8*time.Second
	default:
		return true
	}
}

type coldTailnetStream struct {
	net.Conn
	cancel context.CancelFunc
}

func (c coldTailnetStream) Close() error {
	c.cancel()
	return c.Conn.Close()
}

func (t *managedTailnet) connectColdStream(address string) C.Conn {
	// The TUN may accept TCP before the coordinator and the peer path are ready.
	// Keep the stream alive beyond mihomo's ordinary five-second dial budget.
	client, relay := net.Pipe()
	ctx, cancel := context.WithTimeout(t.ctx, 15*time.Second)
	go func() {
		defer relay.Close()
		remote, err := t.dialTCP(ctx, address)
		cancel()
		<-t.coldStreams
		if err != nil {
			return
		}
		defer remote.Close()
		N.Relay(relay, remote)
	}()
	return outbound.NewConn(coldTailnetStream{Conn: client, cancel: cancel}, t)
}

func (t *managedTailnet) dialTCP(ctx context.Context, address string) (net.Conn, error) {
	if err := t.waitRunning(ctx); err != nil {
		return nil, err
	}
	stack, err := t.server.Netstack(ctx)
	if err != nil {
		return nil, err
	}
	dial := dialer.NetDialerFunc(func(ctx context.Context, _, address string) (net.Conn, error) {
		target, err := netip.ParseAddrPort(address)
		if err != nil {
			return nil, err
		}
		t.discoverPeer(target.Addr())
		return stack.DialContextTCPWithBind(ctx, t.sourceFor(target.Addr()), target)
	})
	options := append(t.DialOptions(), dialer.WithResolver(t.dnsResolver), dialer.WithNetDialer(dial))
	return dialer.NewDialer(options...).DialContext(ctx, "tcp", address)
}

func (t *managedTailnet) sourceFor(addr netip.Addr) netip.Addr {
	v4, v6 := t.server.TailscaleIPs()
	if addr.Is6() {
		return v6
	}
	return v4
}

func (t *managedTailnet) ResolveUDP(ctx context.Context, metadata *C.Metadata) error {
	if metadata.Host != "" {
		if err := t.waitRunning(ctx); err != nil {
			return err
		}
		ip, err := resolver.ResolveIPWithResolver(ctx, metadata.Host, t.dnsResolver)
		if err != nil {
			return err
		}
		metadata.DstIP = ip
	}
	return nil
}

func (t *managedTailnet) ListenPacketContext(ctx context.Context, metadata *C.Metadata) (C.PacketConn, error) {
	if err := t.waitRunning(ctx); err != nil {
		return nil, err
	}
	if err := t.ResolveUDP(ctx, metadata); err != nil {
		return nil, err
	}
	src := t.sourceFor(metadata.DstIP)
	if !src.IsValid() {
		return nil, errors.New("Tailnet address is not ready")
	}
	t.discoverPeer(metadata.DstIP)
	packet, err := t.server.ListenPacket("udp", net.JoinHostPort(src.String(), "0"))
	if err != nil {
		return nil, err
	}
	return outbound.NewPacketConn(packet, t), nil
}

func (*managedTailnet) IsL3Protocol(*C.Metadata) bool { return true }

type tailnetDNS struct{ node *managedTailnet }

func (tailnetDNS) Address() string  { return "ts://" + tailnetProxy }
func (tailnetDNS) ResetConnection() {}

func (transport tailnetDNS) ExchangeContext(ctx context.Context, msg *D.Msg) (*D.Msg, error) {
	if len(msg.Question) != 1 {
		return nil, errors.New("expected one Tailnet DNS question")
	}
	question := msg.Question[0]
	kind, ok := D.TypeToString[question.Qtype]
	if !ok {
		return nil, errors.New("unsupported Tailnet DNS question type")
	}
	if err := transport.node.waitRunning(ctx); err != nil {
		return nil, err
	}
	client, err := transport.node.localClient(ctx)
	if err != nil {
		return nil, err
	}
	wire, _, err := client.QueryDNS(ctx, question.Name, kind)
	if err != nil {
		return nil, err
	}
	response := new(D.Msg)
	if err := response.Unpack(wire); err != nil {
		return nil, err
	}
	response.Id = msg.Id
	return response, nil
}

func (t *managedTailnet) status() map[string]any {
	result := map[string]any{"enabled": true, "backendState": "Starting"}
	select {
	case <-t.ready:
	default:
		return result
	}
	ctx, cancel := context.WithTimeout(t.ctx, 2*time.Second)
	defer cancel()
	client, err := t.localClient(ctx)
	if err != nil {
		result["backendState"] = "Failed"
		result["error"] = "Unable to start the Tailnet node"
		return result
	}
	state, err := client.Status(ctx)
	if err != nil {
		result["backendState"] = "Unavailable"
		return result
	}
	result["backendState"] = state.BackendState
	if state.BackendState == ipn.NeedsLogin.String() {
		if link := tailnetAuthURL(state.AuthURL); link != "" {
			result["authUrl"] = link
		}
	}
	if state.CurrentTailnet != nil {
		suffix := strings.ToLower(strings.Trim(state.CurrentTailnet.MagicDNSSuffix, "."))
		if strings.Contains(suffix, ".") && validHostname(suffix) {
			result["magicDnsSuffix"] = suffix
		}
	}
	if state.Self != nil {
		result["self"] = tailnetPeer(state.Self)
	}
	peers := make([]map[string]any, 0, len(state.Peer))
	for _, key := range state.Peers() {
		if peer := state.Peer[key]; peer != nil {
			peers = append(peers, tailnetPeer(peer))
		}
	}
	result["peers"] = peers
	return result
}

func tailnetAuthURL(raw string) string {
	link, err := url.Parse(raw)
	if err != nil || link.Scheme != "https" || link.Hostname() == "" || link.User != nil ||
		strings.ContainsAny(raw, "\\ 	\r\n") {
		return ""
	}
	host := strings.ToLower(strings.TrimSuffix(link.Hostname(), "."))
	if !isIP(host) && !validHostname(host) {
		return ""
	}
	return link.String()
}

func tailnetPeer(peer *ipnstate.PeerStatus) map[string]any {
	var cidrs []netip.Prefix
	if peer.PrimaryRoutes != nil {
		for _, candidate := range peer.PrimaryRoutes.AsSlice() {
			if candidate.Bits() > 0 {
				cidrs = append(cidrs, candidate)
			}
		}
	}
	var ipv4, ipv6 netip.Addr
	for _, addr := range peer.TailscaleIPs {
		if addr.Is4() && !ipv4.IsValid() {
			ipv4 = addr
		}
		if addr.Is6() && !ipv6.IsValid() {
			ipv6 = addr
		}
	}
	ipString := func(addr netip.Addr) string {
		if addr.IsValid() {
			return addr.String()
		}
		return ""
	}
	return map[string]any{
		"id": peer.ID, "hostname": peer.HostName, "dnsName": strings.TrimSuffix(peer.DNSName, "."), "os": peer.OS,
		"ips": slices.Clone(peer.TailscaleIPs), "ipv4": ipString(ipv4), "ipv6": ipString(ipv6),
		"online": peer.Online, "active": peer.Active, "directAddr": peer.CurAddr, "relay": peer.Relay,
		"rxBytes": peer.RxBytes, "txBytes": peer.TxBytes, "primaryRoutes": cidrs,
	}
}
