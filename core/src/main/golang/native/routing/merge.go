package routing

import (
	"fmt"
	"net/netip"
	"sort"
	"strings"

	"github.com/metacubex/mihomo/component/process"
	"github.com/metacubex/mihomo/config"
	RC "github.com/metacubex/mihomo/rules/common"
)

const (
	direct = "DIRECT"
	reject = "REJECT"
)

// Report says what Apply did.
type Report struct {
	Apps      int      // apps with a rule
	Sites     int      // sites with a rule
	Protected []string // the subscription's rules that go before the user's
	Missing   []string // targets the profile no longer has: their traffic is refused
	Invalid   []string // entries that make no rule
}

// Apply puts the user's rules in front of the profile's own. The order is:
//
//  1. the subscription's rules for the local network and its DIRECT rules for
//     addresses written out (a company's device, say), copied to the front;
//  2. the user's sites, the more precise first;
//  3. the subscription's other special DIRECT rules, those it starts with;
//  4. the user's apps;
//  5. all of the subscription's rules, untouched and in their order.
//
// With no settings the profile is left as it is. A node that has gone gets its
// rule all the same, with REJECT: the traffic fails where the user can see it,
// and never moves to another exit by itself. For the same reason every rule to
// a node has a second one behind it that refuses: the core passes over a rule
// whose node cannot carry UDP, and would go on to the subscription's rules.
func Apply(cfg *config.RawConfig, f *File) *Report {
	r := &Report{}
	if f == nil {
		return r
	}

	targets := targetNames(cfg)
	missing := map[string]bool{}

	rules := func(match, suffix string, t Target) []string {
		line := func(target string) string { return match + "," + target + suffix }

		switch t.Type {
		case TargetDirect:
			return []string{line(direct)}
		case TargetReject:
			return []string{line(reject)}
		}
		if !targets[t.Name] {
			if !missing[t.Name] {
				missing[t.Name] = true
				r.Missing = append(r.Missing, t.Name)
			}
			return []string{line(reject)}
		}
		return []string{line(t.Name), line(reject)}
	}

	var sites, apps []string

	for _, s := range sortedSites(f.Sites) {
		if err := CheckSite(s.Type, s.Value); err != nil {
			r.Invalid = append(r.Invalid, err.Error())
			continue
		}
		r.Sites++

		switch s.Type {
		case SiteDomain:
			sites = append(sites, rules("DOMAIN,"+s.Value, "", s.Target)...)
		case SiteSuffix:
			sites = append(sites, rules("DOMAIN-SUFFIX,"+s.Value, "", s.Target)...)
		case SiteCIDR:
			p := netip.MustParsePrefix(s.Value).Masked()
			kind := "IP-CIDR"
			if p.Addr().Is6() {
				kind = "IP-CIDR6"
			}
			// no-resolve: looking every domain up here would leak the lookups of
			// proxied sites and slow them all down.
			sites = append(sites, rules(kind+","+p.String(), ",no-resolve", s.Target)...)
		}
	}

	seen := map[string]bool{}
	for _, name := range sortedApps(f.Apps) {
		app := f.Apps[name]
		if err := CheckPackage(name); err != nil {
			r.Invalid = append(r.Invalid, err.Error())
			continue
		}
		r.Apps++

		names := []string{name}
		if app.UidName != "" && app.UidName != name {
			if err := CheckPackage(app.UidName); err != nil {
				r.Invalid = append(r.Invalid, err.Error())
			} else {
				names = append(names, app.UidName)
			}
		}
		for _, n := range names {
			if !seen[n] {
				seen[n] = true
				apps = append(apps, rules("PROCESS-NAME,"+n, "", app.Target)...)
			}
		}
	}

	if len(sites) == 0 && len(apps) == 0 {
		return r
	}

	first, second := protectedRules(cfg.Rule)
	r.Protected = append(append([]string{}, first...), second...)

	merged := make([]string, 0, len(first)+len(sites)+len(second)+len(apps)+len(cfg.Rule))
	merged = append(merged, first...)
	merged = append(merged, sites...)
	merged = append(merged, second...)
	merged = append(merged, apps...)
	merged = append(merged, cfg.Rule...)
	cfg.Rule = merged

	if len(apps) > 0 && cfg.FindProcessMode == process.FindProcessOff {
		cfg.FindProcessMode = process.FindProcessStrict
	}

	return r
}

// targetNames are the names a rule may send traffic to.
func targetNames(cfg *config.RawConfig) map[string]bool {
	names := map[string]bool{}
	for _, list := range [][]map[string]any{cfg.Proxy, cfg.ProxyGroup} {
		for _, m := range list {
			if name, _ := m["name"].(string); usableName(name) {
				names[name] = true
			}
		}
	}
	return names
}

// sortedSites are the enabled sites, the more precise first, so that the order
// they were entered in does not matter.
func sortedSites(sites []Site) []Site {
	out := make([]Site, 0, len(sites))
	seen := map[string]bool{}
	for _, s := range sites {
		key := s.Type + "," + s.Value
		if s.Enabled && !seen[key] {
			seen[key] = true
			out = append(out, s)
		}
	}

	rank := func(s Site) (int, int) {
		switch s.Type {
		case SiteDomain:
			return 0, 0
		case SiteSuffix:
			return 1, -strings.Count(s.Value, ".")
		default:
			if p, err := netip.ParsePrefix(s.Value); err == nil {
				return 2, -p.Bits()
			}
			return 2, 0
		}
	}
	sort.SliceStable(out, func(i, j int) bool {
		a, x := rank(out[i])
		b, y := rank(out[j])
		if a != b {
			return a < b
		}
		if x != y {
			return x < y
		}
		return out[i].Value < out[j].Value
	})

	return out
}

func sortedApps(apps map[string]App) []string {
	names := make([]string, 0, len(apps))
	for name := range apps {
		names = append(names, name)
	}
	sort.Strings(names)
	return names
}

// protectedRules picks the subscription's rules that the user's may not cut in
// front of: first are those that go before everything, second those that go
// before the user's apps but after the user's sites. A rule taken from behind
// another kind of rule gets no-resolve, so that moving a copy forward makes no
// lookup the subscription did not make.
func protectedRules(rules []string) (first, second []string) {
	leading := true

	for _, line := range rules {
		tp, payload, target, params := RC.ParseRulePayload(line, true)

		local := isLocal(tp, payload, target)
		address := isDirect(target) && isAddress(tp)

		switch {
		case local || address:
			if !leading {
				line = withNoResolve(tp, line, params)
			}
			first = append(first, line)
		case leading && isSpecial(tp, payload) && isDirect(target):
			second = append(second, line)
		case leading && isSpecial(tp, payload) && isReject(target):
			// passed over: refusing something is no reason to stop looking
		case strings.HasPrefix(tp, "PROCESS-") && (isDirect(target) || isReject(target)):
			// about apps: the user's own choice for an app comes before it
		default:
			leading = false
		}
	}

	return first, second
}

func isDirect(target string) bool { return target == direct }

func isReject(target string) bool { return target == reject || target == "REJECT-DROP" }

func isAddress(tp string) bool {
	switch tp {
	case "IP-CIDR", "IP-CIDR6", "SRC-IP-CIDR", "IP-SUFFIX", "SRC-IP-SUFFIX":
		return true
	}
	return false
}

// isSpecial says whether a rule names something of its own, unlike a list of
// sites (GEOSITE, GEOIP, RULE-SET) or a whole top-level domain.
func isSpecial(tp, payload string) bool {
	switch tp {
	case "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-WILDCARD", "DOMAIN-REGEX":
		return strings.Contains(strings.Trim(payload, "."), ".")
	case "DOMAIN-KEYWORD", "DST-PORT", "SRC-PORT":
		return true
	case "AND", "OR", "NOT":
		up := strings.ToUpper(payload)
		for _, list := range []string{"GEOSITE", "GEOIP", "RULE-SET", "IP-ASN"} {
			if strings.Contains(up, list) {
				return false
			}
		}
		return true
	}
	return false
}

var localPrefixes = func() []netip.Prefix {
	var out []netip.Prefix
	for _, s := range []string{
		"0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
		"172.16.0.0/12", "192.168.0.0/16", "224.0.0.0/3",
		"::/127", "fc00::/7", "fe80::/10", "ff00::/8",
	} {
		out = append(out, netip.MustParsePrefix(s))
	}
	return out
}()

var localDomains = map[string]bool{
	"lan": true, "local": true, "localdomain": true, "localhost": true,
	"home.arpa": true, "internal": true, "intranet": true,
}

var localLists = map[string]bool{
	"lan": true, "lancidr": true, "private": true, "private-ip": true, "private_ip": true,
	"privateip": true, "private-domain": true, "private_domain": true,
}

// isLocal says whether a rule is about the local network or the phone itself.
func isLocal(tp, payload, target string) bool {
	payload = strings.ToLower(payload)

	switch tp {
	case "IP-CIDR", "IP-CIDR6":
		p, err := netip.ParsePrefix(payload)
		if err != nil {
			return false
		}
		for _, l := range localPrefixes {
			if l.Contains(p.Addr()) && p.Bits() >= l.Bits() {
				return true
			}
		}
	case "GEOIP":
		return payload == "lan" || payload == "private"
	case "GEOSITE":
		return payload == "private"
	case "DOMAIN", "DOMAIN-SUFFIX":
		payload = strings.Trim(payload, ".")
		if localDomains[payload] {
			return true
		}
		i := strings.LastIndexByte(payload, '.')
		return i >= 0 && localDomains[payload[i+1:]]
	case "RULE-SET":
		return isDirect(target) && localLists[payload]
	}
	return false
}

func withNoResolve(tp, line string, params []string) string {
	switch tp {
	case "IP-CIDR", "IP-CIDR6", "IP-SUFFIX", "GEOIP", "RULE-SET":
		for _, p := range params {
			if p == RC.NoResolve || p == RC.Src {
				return line
			}
		}
		return line + "," + RC.NoResolve
	}
	return line
}

// String is the report in one line, with no address or domain in it.
func (r *Report) String() string {
	s := fmt.Sprintf("%d apps, %d sites, after %d protected rules", r.Apps, r.Sites, len(r.Protected))
	if len(r.Missing) > 0 {
		s += fmt.Sprintf("; refused, as the profile has no such node: %s", strings.Join(r.Missing, " | "))
	}
	if len(r.Invalid) > 0 {
		s += fmt.Sprintf("; %d entries are not valid", len(r.Invalid))
	}
	return s
}
