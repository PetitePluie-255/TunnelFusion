package mobile

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	P "github.com/metacubex/mihomo/constant/provider"
	"github.com/metacubex/mihomo/hub/executor"
	LC "github.com/metacubex/mihomo/listener/config"
	"github.com/metacubex/mihomo/listener/sing_tun"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

type SocketProtector interface {
	Protect(fd int) bool
}

type protection struct {
	protector SocketProtector
}

var (
	activeSocketProtector atomic.Pointer[protection]
	lifecycleMu           sync.Mutex
	listener              *sing_tun.Listener
	activeConfig          *config.Config
	activePlan            *Plan
	activeTailnet         *managedTailnet
)

func init() {
	dialer.DefaultSocketHook = protectSocket
}

func protectSocket(_, _ string, socket syscall.RawConn) error {
	guard := activeSocketProtector.Load()
	if guard == nil {
		return errors.New("VPN socket protector unavailable")
	}
	var protected bool
	if err := socket.Control(func(fd uintptr) {
		protected = guard.protector.Protect(int(fd))
	}); err != nil {
		return err
	}
	if !protected {
		return errors.New("Android refused to protect the outbound socket")
	}
	return nil
}

// Start borrows fd for the duration of the call and gives the tunnel its own copy.
func (plan *Plan) Start(fd int, protector SocketProtector, home, ifName, gateway, systemDNS string) error {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()

	if activeConfig != nil {
		return errors.New("a tunnel is already running")
	}
	if protector == nil {
		return errors.New("missing VPN socket protector")
	}
	if err := os.MkdirAll(home, 0700); err != nil {
		return err
	}
	C.SetHomeDir(home)
	updateNetwork(ifName, gateway, systemDNS)
	activeSocketProtector.Store(&protection{protector: protector})
	cfg, err := parsePlan(plan)
	if err != nil {
		activeSocketProtector.Store(nil)
		return profileRejection("configuration", err)
	}
	node := attachTailnet(plan, cfg, nil)
	activeConfig, activePlan, activeTailnet = cfg, plan, node
	applyConfig(cfg, plan.selectedProxies)

	dup, err := syscall.Dup(fd)
	if err != nil {
		stopLocked()
		return fmt.Errorf("duplicate VPN descriptor: %w", err)
	}
	syscall.CloseOnExec(dup)
	// These fixed options reach sing-tun's descriptor adoption without the
	// optional routing and interface setup that can fail before adoption.
	listener, err = sing_tun.New(LC.Tun{
		Enable:         true,
		Device:         "TunnelFusion",
		Stack:          C.TunGvisor,
		DNSHijack:      []string{net.JoinHostPort(dnsIPv4, "53"), net.JoinHostPort(dnsIPv6, "53")},
		Inet4Address:   []netip.Prefix{netip.MustParsePrefix(tunIPv4)},
		Inet6Address:   []netip.Prefix{netip.MustParsePrefix(tunIPv6)},
		MTU:            uint32(plan.MTU()),
		FileDescriptor: dup,
	}, tunnel.Tunnel)
	if err != nil {
		stopLocked()
		return fmt.Errorf("attach VPN interface: %w", err)
	}
	if node != nil {
		node.startAsync()
	}
	return nil
}

func parsePlan(plan *Plan) (*config.Config, error) {
	physical := dialer.NewDialer(dialer.WithResolver(resolver.SystemResolver))
	transport := &http.Transport{DialContext: physical.DialContext, DisableKeepAlives: true}
	if err := prepareGeodata(context.Background(), plan.raw, &http.Client{Transport: transport}); err != nil {
		return nil, err
	}
	cfg, err := plan.parse()
	if err != nil {
		return nil, err
	}
	replaceSystemResolvers(cfg.DNS)
	return cfg, nil
}

func profileRejection(stage string, err error) error {
	message := "mihomo rejected the routing " + stage
	cause := err.Error()
	switch {
	case strings.HasPrefix(cause, "could not download "):
		return err
	case strings.HasPrefix(cause, "rules[") && strings.HasSuffix(cause, " not found"):
		message += ": a rule references an undefined target"
	case strings.HasPrefix(cause, "rules["):
		message += ": invalid routing rule"
	case strings.HasPrefix(cause, "proxy ") || strings.HasPrefix(cause, "parse proxy"):
		message += ": invalid proxy definition"
	case strings.HasPrefix(cause, "dns."):
		message += ": invalid DNS configuration"
	}
	return errors.New(message)
}

func (plan *Plan) TryUpdateInboundOnly() bool {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()
	if listener == nil || !plan.applyInboundUpdate(activePlan, activeConfig, activeTailnet) {
		return false
	}
	activePlan = plan
	return true
}

func (plan *Plan) CanReconfigure() bool {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()
	return plan.canReconfigure()
}

func (plan *Plan) canReconfigure() bool {
	return listener != nil && activePlan != nil &&
		plan.InterfaceSignature() == activePlan.InterfaceSignature() &&
		supportsHotReload(plan.raw) && supportsHotReload(activePlan.raw)
}

func (plan *Plan) Reconfigure() error {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()
	if !plan.canReconfigure() {
		return errors.New("configuration requires a new VPN interface")
	}
	cfg, err := parsePlan(plan)
	if err != nil {
		return profileRejection("update", err)
	}
	old := activeConfig
	oldTailnet := activeTailnet
	keepTailnet := oldTailnet != nil && plan.tailnetIdentity == activePlan.tailnetIdentity
	var existing *managedTailnet
	if keepTailnet {
		existing = oldTailnet
	}
	nextTailnet := attachTailnet(plan, cfg, existing)
	selections := selectionsFor(plan, activePlan, old)
	applyConfig(cfg, selections)
	activeConfig, activePlan, activeTailnet = cfg, plan, nextTailnet
	retireConfig(old, keepTailnet)
	if nextTailnet != nil {
		nextTailnet.startAsync()
	}
	return nil
}

func attachTailnet(plan *Plan, cfg *config.Config, existing *managedTailnet) *managedTailnet {
	if plan.tailnet == nil {
		return nil
	}
	if existing != nil {
		existing.inbound.setInbound(plan.inbound)
		cfg.Proxies[tailnetProxy] = activeConfig.Proxies[tailnetProxy]
		return existing
	}
	node := newManagedTailnet(plan)
	cfg.Proxies[tailnetProxy] = adapter.NewProxy(node)
	return node
}

func applyConfig(cfg *config.Config, selections map[string]string) {
	executor.ApplyConfig(cfg, true)
	restoreSelections(cfg, selections)
}

func TailnetStatus() string {
	lifecycleMu.Lock()
	node := activeTailnet
	lifecycleMu.Unlock()
	if node == nil {
		return "{\"enabled\":false}"
	}
	return encodeOutput(node.status())
}

func Stop() {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()
	stopLocked()
}

func stopLocked() {
	if activeConfig == nil {
		return
	}
	tunnel.OnSuspend()
	if listener != nil {
		_ = listener.Close()
		listener = nil
	}
	statistic.DefaultManager.Range(func(connection statistic.Tracker) bool {
		_ = connection.Close()
		return true
	})
	retireConfig(activeConfig, false)
	activeConfig, activePlan, activeTailnet = nil, nil, nil
	tunnel.UpdateProxies(nil, nil)
	tunnel.UpdateRules(nil, nil, nil)
	activeSocketProtector.Store(nil)
}

func retireConfig(cfg *config.Config, keepTailnet bool) {
	for name, proxy := range cfg.Proxies {
		if !keepTailnet || name != tailnetProxy {
			_ = proxy.Close()
		}
	}
	for _, provider := range cfg.Providers {
		closeProvider(provider)
	}
	for _, provider := range cfg.RuleProviders {
		closeProvider(provider)
	}
}

func closeProvider(provider P.Provider) {
	if closer, ok := provider.(interface{ Close() error }); ok {
		_ = closer.Close()
	}
}

func HasTailnetState(home, controlURL, hostname string) (bool, error) {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()
	stateDir, err := tailnetStatePath(controlURL, hostname)
	if err != nil {
		return false, err
	}
	return manageTailnetState(home, stateDir, false)
}

func ResetTailnetState(home, controlURL, hostname string) (bool, error) {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()
	stateDir, err := tailnetStatePath(controlURL, hostname)
	if err != nil {
		return false, err
	}
	if activePlan != nil {
		if tailnetStateOccupied(activePlan, home, stateDir) {
			return false, errors.New("Tailnet identity is in use")
		}
		if len(activePlan.raw.ProxyProvider) != 0 {
			return false, errors.New("cannot verify Tailnet identity with active proxy providers")
		}
	}
	return manageTailnetState(home, stateDir, true)
}
