package tunnel

import (
	"slices"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel"
)

// Quick is what can be switched without opening the app: from the notification,
// and from the tile in the quick settings.
type Quick struct {
	Group  string   `json:"group"` // the group meant; empty when there is none to choose in
	Now    string   `json:"now"`
	Nodes  []string `json:"nodes"`
	Groups []string `json:"groups"` // every group that could be meant instead
}

// notToChoose are the core's own names in a group that are no way out.
var notToChoose = []string{"REJECT", "REJECT-DROP", "PASS", "PASS-RULE", "COMPATIBLE"}

// QueryQuick is the group that wanted names or, where there is none of that name
// to choose in, the one most of the traffic goes by: what no rule names goes by
// MATCH, so its group is the one a user means by "the node".
func QueryQuick(wanted string) *Quick {
	if tunnel.Proxies()["GLOBAL"] == nil { // nothing loaded yet
		return &Quick{Nodes: []string{}, Groups: []string{}}
	}

	groups := QueryProxyGroupNames(true)
	if len(groups) == 0 {
		return &Quick{Nodes: []string{}, Groups: []string{}}
	}

	group := wanted
	if !slices.Contains(groups, group) {
		group = mainGroup(groups)
	}

	quick := &Quick{Group: group, Nodes: []string{}, Groups: groups}
	if g, ok := tunnel.Proxies()[group].Adapter().(outboundgroup.ProxyGroup); ok {
		quick.Now = g.Now()
		for _, p := range g.Proxies() {
			if name := p.Name(); !slices.Contains(notToChoose, name) && !slices.Contains(quick.Nodes, name) {
				quick.Nodes = append(quick.Nodes, name)
			}
		}
	}

	return quick
}

func mainGroup(groups []string) string {
	if tunnel.Mode() == tunnel.Global {
		return groups[0] // GLOBAL
	}

	most, count := groups[0], 0
	named := map[string]int{}
	for _, rule := range tunnel.Rules() {
		to := rule.Adapter()
		if !slices.Contains(groups, to) {
			continue
		}
		if rule.RuleType() == C.MATCH {
			return to
		}
		if rule.RuleType() == C.ProcessName {
			continue // the user's own for single apps
		}
		if named[to]++; named[to] > count {
			most, count = to, named[to]
		}
	}

	return most
}
