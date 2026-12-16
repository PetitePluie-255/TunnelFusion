package mobile

import (
	"maps"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/config"
)

func selectionsFor(next, previous *Plan, old *config.Config) map[string]string {
	selections := make(map[string]string)
	if next.profileID != "" && next.profileID == previous.profileID {
		for name, proxy := range old.Proxies {
			if group, ok := proxy.Adapter().(outboundgroup.ProxyGroup); ok {
				if _, selectable := group.(outboundgroup.SelectAble); selectable {
					selections[name] = group.Now()
				}
			}
		}
	}
	maps.Copy(selections, next.selectedProxies)
	return selections
}

func restoreSelections(cfg *config.Config, selections map[string]string) {
	for group, selected := range selections {
		if selected != tailnetProxy && cfg.Proxies[group] != nil {
			if selector, ok := cfg.Proxies[group].Adapter().(outboundgroup.SelectAble); ok {
				_ = selector.Set(selected)
			}
		}
	}
}

func (plan *Plan) applyInboundUpdate(previous *Plan, cfg *config.Config, node *managedTailnet) bool {
	if previous == nil || cfg == nil || node == nil ||
		plan.tailnet == nil || plan.coreSignature != previous.coreSignature {
		return false
	}
	node.inbound.setInbound(plan.inbound)
	restoreSelections(cfg, plan.selectedProxies)
	return true
}
