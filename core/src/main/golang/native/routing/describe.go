package routing

import (
	"sort"
	"strings"

	"github.com/metacubex/mihomo/config"
)

// TargetInfo is a node or a group the user can choose.
type TargetInfo struct {
	Name    string `json:"name"`
	Type    string `json:"type"`
	IsGroup bool   `json:"isGroup"`
	// UDP is false when the node is known not to carry UDP: UDP sent to it is
	// refused. A group's depends on what it has selected, and reads as true.
	UDP bool `json:"udp"`
	// Now is what a group has selected before anyone chooses: its first member.
	Now string `json:"now"`
}

// Info is what the settings pages show of a profile.
type Info struct {
	Mode      string       `json:"mode"`
	Targets   []TargetInfo `json:"targets"`
	Protected []string     `json:"protected"`
}

// Describe lists what rules of a profile can use. Nodes that come from a
// proxy-provider are not in it: a rule can only reach them through a group.
func Describe(cfg *config.RawConfig) *Info {
	info := &Info{Mode: cfg.Mode.String(), Targets: []TargetInfo{}, Protected: []string{}}

	for _, m := range cfg.ProxyGroup {
		name, _ := m["name"].(string)
		if !usableName(name) {
			continue
		}
		typ, _ := m["type"].(string)
		t := TargetInfo{Name: name, Type: typ, IsGroup: true, UDP: true}
		if off, _ := m["disable-udp"].(bool); off {
			t.UDP = false
		}
		if members, ok := m["proxies"].([]any); ok && len(members) > 0 && typ == "select" {
			t.Now, _ = members[0].(string)
		}
		info.Targets = append(info.Targets, t)
	}
	for _, m := range cfg.Proxy {
		name, _ := m["name"].(string)
		if !usableName(name) {
			continue
		}
		typ, _ := m["type"].(string)
		info.Targets = append(info.Targets, TargetInfo{Name: name, Type: typ, UDP: carriesUDP(typ, m)})
	}

	first, second := protectedRules(cfg.Rule)
	info.Protected = append(append(info.Protected, first...), second...)

	return info
}

// carriesUDP follows the core: these types need `udp: true`, others always
// carry it or never do.
func carriesUDP(typ string, m map[string]any) bool {
	switch typ {
	case "http", "ssh":
		return false
	case "ss", "ssr", "socks5", "vmess", "vless", "trojan", "snell", "anytls", "wireguard", "gost-relay", "openvpn", "mieru":
		on, _ := m["udp"].(bool)
		return on
	}
	return true
}

// Secrets are the values of a profile that a log must not be passed on with:
// where its nodes are and what opens them.
func Secrets(cfg *config.RawConfig, more ...string) []string {
	set := map[string]bool{}
	add := func(v string) {
		if v = strings.TrimSpace(v); len(v) >= 4 && v != "127.0.0.1" && v != "localhost" {
			set[v] = true
		}
	}

	var walk func(key string, v any)
	walk = func(key string, v any) {
		switch v := v.(type) {
		case map[string]any:
			for k, x := range v {
				walk(k, x)
			}
		case map[any]any:
			for k, x := range v {
				k, _ := k.(string)
				walk(k, x)
			}
		case []any:
			for _, x := range v {
				walk(key, x)
			}
		case string:
			if secretKeys[strings.ToLower(key)] {
				add(v)
			}
		}
	}
	for _, m := range cfg.Proxy {
		walk("", m)
	}
	for _, m := range cfg.ProxyProvider {
		walk("", m)
	}
	for _, m := range cfg.RuleProvider {
		walk("", m)
	}
	for _, a := range cfg.Authentication {
		add(a)
	}
	add(cfg.Secret)
	for _, v := range more {
		add(v)
	}

	out := make([]string, 0, len(set))
	for v := range set {
		out = append(out, v)
	}
	// The longer first: one may be part of another.
	sort.Slice(out, func(i, j int) bool {
		if len(out[i]) != len(out[j]) {
			return len(out[i]) > len(out[j])
		}
		return out[i] < out[j]
	})
	return out
}

var secretKeys = map[string]bool{
	"server": true, "password": true, "passwd": true, "uuid": true, "username": true,
	"psk": true, "token": true, "auth": true, "auth-str": true, "auth_str": true, "obfs-password": true,
	"private-key": true, "public-key": true, "pre-shared-key": true, "short-id": true,
	"private-key-passphrase": true, "auth-key": true, "control-url": true, "url": true, "ip": true, "ipv6": true,
}
