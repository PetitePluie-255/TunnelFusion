//go:build with_gvisor

package mobile

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/netip"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
)

func TestInboundPolicy(t *testing.T) {
	for _, tc := range []struct {
		name  string
		input inboundSettings
		ssh   uint16
		web   uint16
		bad   bool
	}{
		{name: "default"},
		{name: "disabled", input: inboundSettings{"disabled", nil}},
		{name: "list", input: inboundSettings{"allow_list", []inboundRule{{22, 8022}}}, ssh: 8022},
		{name: "all", input: inboundSettings{"allow_all", []inboundRule{{22, 8022}}}, ssh: 8022, web: 80},
		{name: "empty list", input: inboundSettings{"allow_list", nil}, bad: true},
		{name: "bad mode", input: inboundSettings{"external", nil}, bad: true},
		{name: "port zero", input: inboundSettings{"allow_all", []inboundRule{{0, 22}}}, bad: true},
		{name: "port overflow", input: inboundSettings{"allow_list", []inboundRule{{22, 65536}}}, bad: true},
		{name: "duplicate", input: inboundSettings{"allow_all", []inboundRule{{22, 8022}, {22, 9022}}}, bad: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			policy, err := parseInbound(tc.input)
			if (err != nil) != tc.bad {
				t.Fatalf("unexpected validation result: %v", err)
			}
			if policy.resolve(22) != tc.ssh || policy.resolve(80) != tc.web {
				t.Fatal("wrong port resolution")
			}
		})
	}
}

func TestInboundOnlySelf(t *testing.T) {
	v4 := netip.MustParseAddr("100.64.0.2")
	v6 := netip.MustParseAddr("fd7a:115c:a1e0::2")
	for _, ip := range []netip.Addr{v4, v6} {
		if !isSelfInboundIP(ip, v4, v6) {
			t.Errorf("rejected self address %v", ip)
		}
	}
	for _, ip := range []netip.Addr{
		{}, netip.MustParseAddr("100.100.100.100"), netip.MustParseAddr("100.64.0.3"),
		netip.MustParseAddr("fd7a:115c:a1e0::3"), netip.MustParseAddr("192.168.1.1"),
	} {
		if isSelfInboundIP(ip, v4, v6) {
			t.Errorf("accepted non-self address %v", ip)
		}
	}
}

func newInboundTest(t *testing.T, settings inboundSettings) *tailnetInbound {
	t.Helper()
	inbound := &tailnetInbound{slots: make(chan struct{}, inboundLimit)}
	inbound.setInbound(testInboundPolicy(t, settings))
	return inbound
}

func testInboundPolicy(t *testing.T, settings inboundSettings) *inboundPolicy {
	t.Helper()
	policy, err := parseInbound(settings)
	if err != nil {
		t.Fatal(err)
	}
	return policy
}

func waitInbound(t *testing.T, done <-chan struct{}) {
	t.Helper()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("inbound operation did not finish")
	}
}

func exchangeInbound(t *testing.T, from net.Conn, to net.Conn, message string) {
	t.Helper()
	result := make(chan error, 1)
	go func() {
		_, err := from.Write([]byte(message))
		result <- err
	}()
	got := make([]byte, len(message))
	_ = to.SetReadDeadline(time.Now().Add(3 * time.Second))
	if _, err := io.ReadFull(to, got); err != nil || string(got) != message {
		t.Fatalf("got %q, err %v, want %q", got, err, message)
	}
	if err := <-result; err != nil {
		t.Fatal(err)
	}
}

func TestInboundTCPLoopback(t *testing.T) {
	listen := func() *net.TCPListener {
		l, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = l.Close() })
		_ = l.SetDeadline(time.Now().Add(3 * time.Second))
		return l
	}
	service := listen()
	tailSocket := listen()
	remote, err := net.DialTCP("tcp4", nil, tailSocket.Addr().(*net.TCPAddr))
	if err != nil {
		t.Fatal(err)
	}
	defer remote.Close()
	accepted, err := tailSocket.AcceptTCP()
	if err != nil {
		t.Fatal(err)
	}
	defer accepted.Close()
	inbound := newInboundTest(t, inboundSettings{"allow_list", []inboundRule{{22, service.Addr().(*net.TCPAddr).Port}}})
	done := make(chan struct{})
	go func() {
		defer close(done)
		inbound.forward(t.Context(), accepted, 22, "tcp", dialInboundLoopback)
	}()
	app, err := service.AcceptTCP()
	if err != nil {
		t.Fatal(err)
	}
	defer app.Close()
	exchangeInbound(t, remote, app, "request")
	if err := remote.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	if _, err := app.Read(make([]byte, 1)); !errors.Is(err, io.EOF) {
		t.Fatalf("did not relay half-close: %v", err)
	}
	exchangeInbound(t, app, remote, "reply after half-close")
	if err := app.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	waitInbound(t, done)
}

func TestInboundUDPLoopback(t *testing.T) {
	app, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer app.Close()
	_ = app.SetDeadline(time.Now().Add(3 * time.Second))
	peer, remote := net.Pipe()
	defer remote.Close()
	inbound := newInboundTest(t, inboundSettings{"allow_list", []inboundRule{{53, app.LocalAddr().(*net.UDPAddr).Port}}})
	done := make(chan struct{})
	go func() {
		defer close(done)
		inbound.forward(t.Context(), peer, 53, "udp", dialInboundLoopback)
	}()
	_ = remote.SetDeadline(time.Now().Add(3 * time.Second))
	for _, want := range []string{"packet", "second packet"} {
		if _, err := remote.Write([]byte(want)); err != nil {
			t.Fatal(err)
		}
		buf := make([]byte, 100)
		n, addr, err := app.ReadFromUDP(buf)
		if err != nil || string(buf[:n]) != want {
			t.Fatalf("got %q, err %v", buf[:n], err)
		}
		if _, err := app.WriteToUDP(buf[:n], addr); err != nil {
			t.Fatal(err)
		}
		n, err = remote.Read(buf)
		if err != nil || string(buf[:n]) != want {
			t.Fatalf("got reply %q, err %v", buf[:n], err)
		}
	}
	inbound.setInbound(nil)
	waitInbound(t, done)
}

func TestInboundPolicyRevokesActiveAndPendingSessions(t *testing.T) {
	initial := inboundSettings{"allow_list", []inboundRule{{22, 8022}, {53, 8053}, {80, 8080}}}
	for _, tc := range []struct {
		name string
		next inboundSettings
		keep bool
	}{
		{"disable", inboundSettings{"disabled", nil}, false},
		{"remove", inboundSettings{"allow_list", []inboundRule{{80, 8080}}}, true},
		{"remap", inboundSettings{"allow_all", []inboundRule{{22, 9022}, {53, 9053}, {80, 8080}}}, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			inbound := newInboundTest(t, initial)
			defer inbound.setInbound(nil)
			live := func(port uint16, network string) (net.Conn, net.Conn, <-chan struct{}) {
				peer, remote := net.Pipe()
				local, app := net.Pipe()
				t.Cleanup(func() { _ = remote.Close(); _ = app.Close() })
				done := make(chan struct{})
				go func() {
					defer close(done)
					inbound.forward(t.Context(), peer, port, network, func(context.Context, string, uint16) (net.Conn, error) {
						return local, nil
					})
				}()
				exchangeInbound(t, remote, app, "active")
				return remote, app, done
			}
			remoteTCP, appTCP, tcpDone := live(22, "tcp")
			remoteUDP, appUDP, udpDone := live(53, "udp")
			kept, app, keepDone := live(80, "tcp")
			peer, remote := net.Pipe()
			defer remote.Close()
			late, lateApp := net.Pipe()
			defer lateApp.Close()
			started, cancelled, pendingDone := make(chan struct{}), make(chan struct{}), make(chan struct{})
			go func() {
				defer close(pendingDone)
				inbound.forward(t.Context(), peer, 22, "tcp", func(ctx context.Context, _ string, _ uint16) (net.Conn, error) {
					close(started)
					<-ctx.Done()
					close(cancelled)
					return late, nil
				})
			}()
			waitInbound(t, started)
			next := testInboundPolicy(t, tc.next)
			updated := make(chan struct{})
			go func() {
				inbound.setInbound(next)
				close(updated)
			}()
			for _, done := range []<-chan struct{}{updated, tcpDone, udpDone, cancelled, pendingDone} {
				waitInbound(t, done)
			}
			for _, closed := range []net.Conn{remoteTCP, appTCP, remoteUDP, appUDP, remote, lateApp} {
				_ = closed.SetReadDeadline(time.Now().Add(time.Second))
				if _, err := closed.Read(make([]byte, 1)); !errors.Is(err, io.EOF) {
					t.Fatalf("session socket was not closed: %v", err)
				}
			}
			if tc.keep {
				exchangeInbound(t, kept, app, "unaffected")
				exchangeInbound(t, app, kept, "reply")
			} else {
				waitInbound(t, keepDone)
			}
		})
	}
}

func TestInboundFastUpdateWithProvidersAndLiveSelection(t *testing.T) {
	yaml := `proxy-providers:
  source: {type: file, path: source.yaml}
proxies: [{name: node, type: direct}]
proxy-groups: [{name: Choice, type: select, proxies: [DIRECT, node]}]
rules: ["MATCH,Choice"]
`
	input := settings{ProxyYAML: &yaml, ProfileID: "profile", Tailnet: testTailnet(),
		SelectedProxies: map[string]string{"Choice": "DIRECT"}}
	build := func() *Plan {
		t.Helper()
		raw, err := json.Marshal(input)
		if err != nil {
			t.Fatal(err)
		}
		plan, err := BuildPlan(string(raw))
		if err != nil {
			t.Fatal(err)
		}
		return plan
	}
	old := build()
	cfg, err := old.parse()
	if err != nil {
		t.Fatal(err)
	}
	group := cfg.Proxies["Choice"].Adapter().(outboundgroup.ProxyGroup)
	restoreSelections(cfg, map[string]string{"Choice": "node"})
	input.SelectedProxies["Choice"] = "node"
	input.Tailnet.Inbound = inboundSettings{"allow_list", []inboundRule{{22, 8022}}}
	next := build()
	if supportsHotReload(old.raw) || supportsHotReload(next.raw) {
		t.Fatal("profile should require a rebuild through normal reconfigure")
	}
	node := &managedTailnet{}
	if !next.applyInboundUpdate(old, cfg, node) || node.inbound.policy.Load().resolve(22) != 8022 || group.Now() != "node" {
		t.Fatal("inbound update failed to preserve active config and live selection")
	}
	input.ProfileID = "other"
	if build().applyInboundUpdate(old, cfg, node) {
		t.Fatal("fast path accepted a different profile")
	}
}

func TestTailnetAuthURL(t *testing.T) {
	for _, link := range []string{"https://login.tailscale.com/a/test", "https://headscale.example.org:8443/register/test", "https://[2001:db8::1]/register/test"} {
		if got := tailnetAuthURL(link); got != link {
			t.Errorf("rejected valid HTTPS URL %q", link)
		}
	}
	for _, link := range []string{
		"", "http://example.org/login", "intent://example.org", "javascript:alert(1)", "//example.org",
		"https://", "https://example.org@evil.org", "https://example.org\\@evil.org", "https://example.org/\nlogin",
		"https://example.org%2f.evil.org",
	} {
		if got := tailnetAuthURL(link); got != "" {
			t.Errorf("accepted invalid URL %q", link)
		}
	}
}
