package tunnel

import (
	"sync"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/constant/provider"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
)

type namedGroup struct {
	proxy C.Proxy
	group outboundgroup.ProxyGroup
}

func findGroup(name string) *namedGroup {
	p := tunnel.Proxies()[name]

	if p == nil {
		log.Warnln("Request health check for `%s`: not found", name)

		return nil
	}

	g, ok := p.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		log.Warnln("Request health check for `%s`: invalid type %s", name, p.Type().String())

		return nil
	}

	return &namedGroup{p, g}
}

// HealthCheck tests the nodes of a group. Groups that choose by themselves
// also need the core's own check, as that is what they choose by.
func HealthCheck(name string) {
	g := findGroup(name)
	if g == nil {
		return
	}

	if g.proxy.Type() != C.Selector {
		wg := &sync.WaitGroup{}

		for _, pr := range g.group.Providers() {
			wg.Add(1)

			go func(provider provider.ProxyProvider) {
				provider.HealthCheck()

				wg.Done()
			}(pr)
		}

		wg.Wait()
	}

	testDelays(g.group.Proxies(), testURLOf(g.proxy))
}

func HealthCheckAll() {
	for _, g := range QueryProxyGroupNames(false) {
		go func(group string) {
			HealthCheck(group)
		}(g)
	}
}
