package routing

import (
	"net/netip"
	"strings"

	C "github.com/metacubex/mihomo/constant"
)

// Changed tells the connections that a change of the settings concerns, so
// that they can be closed and made again through the new exit while the others
// go on. It returns nil when nothing changed.
func Changed(before, after *File) func(m *C.Metadata) bool {
	apps := map[string]bool{}
	mark := func(name string, a App) {
		apps[strings.ToLower(name)] = true
		if a.UidName != "" {
			apps[strings.ToLower(a.UidName)] = true
		}
	}
	for name, a := range before.Apps {
		if b, ok := after.Apps[name]; !ok || a != b {
			mark(name, a)
		}
	}
	for name, a := range after.Apps {
		if b, ok := before.Apps[name]; !ok || a != b {
			mark(name, a)
		}
	}

	var sites []Site
	diff := func(a, b []Site) {
		have := map[Site]bool{}
		for _, s := range b {
			if s.Enabled {
				have[s] = true
			}
		}
		for _, s := range a {
			if s.Enabled && !have[s] {
				sites = append(sites, s)
			}
		}
	}
	diff(before.Sites, after.Sites)
	diff(after.Sites, before.Sites)

	if len(apps) == 0 && len(sites) == 0 {
		return nil
	}

	return func(m *C.Metadata) bool {
		// The core asks whose a connection is only when a rule needs it, so a
		// connection made before there was an app rule may have no name.
		if len(apps) > 0 && (m.Process == "" || apps[strings.ToLower(m.Process)]) {
			return true
		}
		for _, s := range sites {
			if s.matches(m) {
				return true
			}
		}
		return false
	}
}

func (s Site) matches(m *C.Metadata) bool {
	host := strings.ToLower(m.RuleHost())
	switch s.Type {
	case SiteDomain:
		return host == s.Value
	case SiteSuffix:
		return host == s.Value || strings.HasSuffix(host, "."+s.Value)
	case SiteCIDR:
		p, err := netip.ParsePrefix(s.Value)
		return err == nil && host == "" && p.Masked().Contains(m.DstIP.Unmap())
	}
	return false
}
