package mobile

import (
	"context"
	"errors"
	"net/url"
	"slices"
	"sync"
	"time"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel"
)

const defaultTestURL = "https://www.gstatic.com/generate_204"

type proxyMember struct {
	Name    string `json:"name"`
	Type    string `json:"type"`
	UDP     bool   `json:"udp"`
	DelayMS uint16 `json:"delayMs,omitempty"`
}

type proxyGroup struct {
	Name       string        `json:"name"`
	Type       string        `json:"type"`
	Selectable bool          `json:"selectable"`
	Now        string        `json:"now"`
	Exit       string        `json:"exit,omitempty"`
	Proxies    []proxyMember `json:"proxies"`
}

func ProxyGroups() string {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()
	result := make([]proxyGroup, 0)
	if activeConfig == nil || activePlan.routingMode == tunnel.Direct {
		return "[]"
	}
	names := []string{"GLOBAL"}
	if activePlan.routingMode != tunnel.Global {
		names = names[:0]
		for _, def := range activePlan.raw.ProxyGroup {
			if name, ok := def["name"].(string); ok {
				names = append(names, name)
			}
		}
	}
	for _, name := range names {
		proxy := activeConfig.Proxies[name]
		if proxy == nil {
			continue
		}
		group, ok := proxy.Adapter().(outboundgroup.ProxyGroup)
		if !ok || group.Hidden() {
			continue
		}
		_, selectable := group.(outboundgroup.SelectAble)
		row := proxyGroup{Name: name, Type: proxy.Type().String(), Selectable: selectable, Now: group.Now()}
		row.Exit = effectiveProxyExit(proxy, row.Now)
		for _, member := range group.Proxies() {
			if member.Name() == tailnetProxy {
				continue
			}
			delay := member.LastDelayForTestUrl(defaultTestURL)
			if delay == ^uint16(0) {
				delay = 0
			}
			row.Proxies = append(row.Proxies, proxyMember{member.Name(), member.Type().String(), member.SupportUDP(), delay})
		}
		result = append(result, row)
	}
	return encodeOutput(result)
}

func effectiveProxyExit(node C.Proxy, member string) string {
	seen := make(map[string]bool)
	for {
		group, ok := node.Adapter().(outboundgroup.ProxyGroup)
		if !ok {
			return node.Name()
		}
		if node.Type() == C.LoadBalance || seen[node.Name()] || member == tailnetProxy {
			return ""
		}
		seen[node.Name()] = true
		var selected C.Proxy
		for _, candidate := range group.Proxies() {
			if candidate.Name() == member {
				selected = candidate
				break
			}
		}
		if selected == nil {
			return ""
		}
		node = selected
		if nested, ok := node.Adapter().(outboundgroup.ProxyGroup); ok {
			member = nested.Now()
		}
	}
}

func SelectProxy(groupName, member string) error {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()
	if activeConfig == nil || member == tailnetProxy {
		return errors.New("proxy selection unavailable")
	}
	if node := activeConfig.Proxies[groupName]; node != nil {
		if group, ok := node.Adapter().(outboundgroup.SelectAble); ok {
			return group.Set(member)
		}
	}
	return errors.New("proxy group cannot be selected")
}

func URLTestGroup(groupName, address string, timeoutMS int64) (string, error) {
	if address == "" {
		address = defaultTestURL
	}
	target, err := url.Parse(address)
	if err != nil || target.Scheme != "https" || target.Hostname() == "" || target.User != nil {
		return "", errors.New("latency test requires an HTTPS URL")
	}
	if timeoutMS <= 0 || timeoutMS > 15000 {
		timeoutMS = 5000
	}

	lifecycleMu.Lock()
	var candidates []C.Proxy
	if activeConfig != nil {
		if node := activeConfig.Proxies[groupName]; node != nil {
			if group, ok := node.Adapter().(outboundgroup.ProxyGroup); ok {
				candidates = slices.Clone(group.Proxies())
			}
		}
	}
	lifecycleMu.Unlock()
	if candidates == nil {
		return "", errors.New("proxy group unavailable")
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMS)*time.Millisecond)
	defer cancel()
	semaphore := make(chan struct{}, 8)
	var wg sync.WaitGroup
	var results sync.Map
	for _, candidate := range candidates {
		if candidate.Name() == tailnetProxy {
			continue
		}
		wg.Go(func() {
			select {
			case semaphore <- struct{}{}:
				defer func() { <-semaphore }()
			case <-ctx.Done():
				return
			}
			if delay, err := candidate.URLTest(ctx, address, nil); err == nil {
				results.Store(candidate.Name(), delay)
			}
		})
	}
	wg.Wait()
	delays := make(map[string]uint16)
	results.Range(func(key, value any) bool {
		delays[key.(string)] = value.(uint16)
		return true
	})
	return encodeOutput(delays), nil
}
