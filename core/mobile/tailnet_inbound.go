package mobile

import (
	"context"
	"errors"
	"io"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/metacubex/tailscale/types/nettype"
)

const inboundLimit = 128
const inboundUDPIdle = 60 * time.Second

type inboundSettings struct {
	Mode  string
	Rules []inboundRule
}

type inboundRule struct {
	TailnetPort int
	LocalPort   int
}

type inboundPolicy struct {
	all   bool
	ports map[uint16]uint16
}

func parseInbound(settings inboundSettings) (*inboundPolicy, error) {
	switch settings.Mode {
	case "", "disabled":
		return nil, nil
	case "allow_list":
		if len(settings.Rules) == 0 {
			return nil, errors.New("specify at least one inbound port")
		}
	case "allow_all":
	default:
		return nil, errors.New("invalid inbound mode")
	}
	policy := &inboundPolicy{all: settings.Mode == "allow_all", ports: make(map[uint16]uint16)}
	for _, rule := range settings.Rules {
		if rule.TailnetPort < 1 || rule.TailnetPort > 65535 || rule.LocalPort < 1 || rule.LocalPort > 65535 {
			return nil, errors.New("inbound ports must be between 1 and 65535")
		}
		port := uint16(rule.TailnetPort)
		if _, exists := policy.ports[port]; exists {
			return nil, errors.New("duplicate inbound port")
		}
		policy.ports[port] = uint16(rule.LocalPort)
	}
	return policy, nil
}

func (p *inboundPolicy) resolve(port uint16) uint16 {
	if p == nil {
		return 0
	}
	if local := p.ports[port]; local != 0 {
		return local
	}
	if p.all {
		return port
	}
	return 0
}

type tailnetInbound struct {
	policy    atomic.Pointer[inboundPolicy]
	inboundMu sync.Mutex
	sessions  map[*inboundSession]struct{}
	slots     chan struct{}
}

type inboundSession struct {
	tailnetPort uint16
	localPort   uint16
	ctx         context.Context
	cancel      context.CancelFunc
	peer        net.Conn

	mu     sync.Mutex
	local  net.Conn
	closed bool
}

func (s *inboundSession) attach(local net.Conn) bool {
	s.mu.Lock()
	if !s.closed {
		s.local = local
		s.mu.Unlock()
		return true
	}
	s.mu.Unlock()
	_ = local.Close()
	return false
}

func (s *inboundSession) close() {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return
	}
	s.closed = true
	local := s.local
	s.mu.Unlock()
	s.cancel()
	_ = s.peer.Close()
	if local != nil {
		_ = local.Close()
	}
}

func (t *tailnetInbound) setInbound(next *inboundPolicy) {
	t.inboundMu.Lock()
	t.policy.Store(next)
	var removed []*inboundSession
	for session := range t.sessions {
		if next.resolve(session.tailnetPort) != session.localPort {
			delete(t.sessions, session)
			removed = append(removed, session)
		}
	}
	t.inboundMu.Unlock()
	for _, session := range removed {
		session.close()
	}
}

func (t *tailnetInbound) admit(ctx context.Context, peer net.Conn, port uint16) *inboundSession {
	t.inboundMu.Lock()
	defer t.inboundMu.Unlock()
	local := t.policy.Load().resolve(port)
	if local == 0 || ctx.Err() != nil {
		return nil
	}
	select {
	case t.slots <- struct{}{}:
	default:
		return nil
	}
	ctx, cancel := context.WithCancel(ctx)
	session := &inboundSession{tailnetPort: port, localPort: local, ctx: ctx, cancel: cancel, peer: peer}
	if t.sessions == nil {
		t.sessions = make(map[*inboundSession]struct{})
	}
	t.sessions[session] = struct{}{}
	return session
}

func (t *tailnetInbound) finish(session *inboundSession) {
	session.close()
	t.inboundMu.Lock()
	delete(t.sessions, session)
	t.inboundMu.Unlock()
	<-t.slots
}

func (t *managedTailnet) acceptsInbound(dst netip.AddrPort) bool {
	if t.inbound.policy.Load().resolve(dst.Port()) == 0 {
		return false
	}
	v4, v6 := t.server.TailscaleIPs()
	return isSelfInboundIP(dst.Addr(), v4, v6)
}

func isSelfInboundIP(dst, v4, v6 netip.Addr) bool {
	return dst.IsValid() && (dst == v4 || dst == v6)
}

func (t *managedTailnet) fallbackTCP(_, dst netip.AddrPort) (func(net.Conn), bool) {
	if !t.acceptsInbound(dst) {
		return nil, true
	}
	return func(peer net.Conn) {
		t.inbound.forward(t.ctx, peer, dst.Port(), "tcp", dialInboundLoopback)
	}, true
}

func (t *managedTailnet) fallbackUDP(_, dst netip.AddrPort) (func(nettype.ConnPacketConn), bool) {
	if !t.acceptsInbound(dst) {
		return nil, true
	}
	return func(peer nettype.ConnPacketConn) {
		t.inbound.forward(t.ctx, peer, dst.Port(), "udp", dialInboundLoopback)
	}, true
}

type inboundDial func(context.Context, string, uint16) (net.Conn, error)

func dialInboundLoopback(ctx context.Context, network string, port uint16) (net.Conn, error) {
	dialer := net.Dialer{Timeout: 3 * time.Second}
	service := strconv.Itoa(int(port))
	local, err := dialer.DialContext(ctx, network+"4", net.JoinHostPort("127.0.0.1", service))
	if network == "tcp" && errors.Is(err, syscall.ECONNREFUSED) {
		return dialer.DialContext(ctx, "tcp6", net.JoinHostPort("::1", service))
	}
	return local, err
}

func (t *tailnetInbound) forward(ctx context.Context, peer net.Conn, port uint16, network string, dial inboundDial) {
	session := t.admit(ctx, peer, port)
	if session == nil {
		_ = peer.Close()
		return
	}
	defer t.finish(session)
	stop := context.AfterFunc(session.ctx, session.close)
	defer stop()
	local, err := dial(session.ctx, network, session.localPort)
	if err != nil || !session.attach(local) {
		return
	}
	done := make(chan struct{})
	if network == "udp" {
		reset := func() {
			deadline := time.Now().Add(inboundUDPIdle)
			_ = peer.SetReadDeadline(deadline)
			_ = local.SetReadDeadline(deadline)
		}
		reset()
		go func() {
			defer close(done)
			relayInboundPackets(peer, local, reset)
			session.close()
		}()
		relayInboundPackets(local, peer, reset)
		session.close()
	} else {
		relay := func(dst, src net.Conn) {
			if _, err := io.Copy(dst, src); err != nil {
				session.close()
			} else if half, ok := dst.(interface{ CloseWrite() error }); ok {
				_ = half.CloseWrite()
			} else {
				session.close()
			}
		}
		go func() {
			defer close(done)
			relay(local, peer)
		}()
		relay(peer, local)
	}
	<-done
}

func relayInboundPackets(dst, src net.Conn, activity func()) {
	buf := make([]byte, 65535)
	for {
		n, err := src.Read(buf)
		if err != nil {
			return
		}
		if _, err = dst.Write(buf[:n]); err != nil {
			return
		}
		activity()
	}
}
