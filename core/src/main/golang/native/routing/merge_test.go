package routing

import (
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"

	"github.com/metacubex/mihomo/component/process"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
)

// subscription is shaped like the one this was made for. Every address in it is
// from the documentation ranges, and there is nothing to log in to.
const subscription = `
mode: rule
proxies:
  - {name: VMISS, type: socks5, server: 192.0.2.10, port: 1080, udp: true}
  - {name: Taxi-JP-Tsubasa, type: socks5, server: 127.0.0.1, port: 7899, udp: true}
  - {name: Taxi-JP-Reality, type: socks5, server: 192.0.2.20, port: 1080}
proxy-groups:
  - {name: PROXY, type: select, proxies: [Taxi-JP-Tsubasa, Taxi-JP-Reality, VMISS]}
  - {name: GOOGLE, type: select, proxies: [VMISS, Taxi-JP-Tsubasa, Taxi-JP-Reality]}
rules:
  - IP-CIDR,203.0.113.7/32,DIRECT,no-resolve
  - DOMAIN-SUFFIX,device.example.com,DIRECT
  - AND,((NETWORK,UDP),(DST-PORT,443)),REJECT
  - DOMAIN-SUFFIX,google.com,GOOGLE
  - DOMAIN-SUFFIX,youtube.com,GOOGLE
  - DOMAIN-SUFFIX,cn,DIRECT
  - DOMAIN-SUFFIX,example.cn,DIRECT
  - IP-CIDR,192.168.0.0/16,DIRECT
  - GEOIP,LAN,DIRECT,no-resolve
  - MATCH,PROXY
`

func parse(t testing.TB, text string) *config.RawConfig {
	t.Helper()
	cfg, err := config.UnmarshalRawConfig([]byte(text))
	if err != nil {
		t.Fatal(err)
	}
	return cfg
}

func node(name string) Target { return Target{Type: TargetProxy, Name: name} }

var (
	toDirect = Target{Type: TargetDirect}
	toReject = Target{Type: TargetReject}
)

func suffix(v string, to Target) Site {
	return Site{Type: SiteSuffix, Value: v, Target: to, Enabled: true}
}

func TestApplyOrder(t *testing.T) {
	cfg := parse(t, subscription)
	original := append([]string{}, cfg.Rule...)

	r := Apply(cfg, &File{
		Apps: map[string]App{
			"com.b.browser": {Target: node("PROXY")},
			"com.a.muse":    {Target: node("VMISS")},
			"com.c.bank":    {Target: toDirect},
			"com.d.ads":     {Target: toReject},
		},
		Sites: []Site{
			{Type: SiteCIDR, Value: "198.51.100.0/24", Target: node("VMISS"), Enabled: true},
			suffix("example.org", node("PROXY")),
			suffix("deep.example.org", node("VMISS")),
			{Type: SiteDomain, Value: "example.org", Target: toDirect, Enabled: true},
			{Type: SiteSuffix, Value: "off.example.org", Target: toReject, Enabled: false},
			{Type: SiteCIDR, Value: "2001:db8::/32", Target: toDirect, Enabled: true},
		},
	})

	want := append([]string{
		"IP-CIDR,203.0.113.7/32,DIRECT,no-resolve",
		"IP-CIDR,192.168.0.0/16,DIRECT,no-resolve",
		"GEOIP,LAN,DIRECT,no-resolve",
		"DOMAIN,example.org,DIRECT",
		"DOMAIN-SUFFIX,deep.example.org,VMISS",
		"DOMAIN-SUFFIX,deep.example.org,REJECT",
		"DOMAIN-SUFFIX,example.org,PROXY",
		"DOMAIN-SUFFIX,example.org,REJECT",
		"IP-CIDR6,2001:db8::/32,DIRECT,no-resolve",
		"IP-CIDR,198.51.100.0/24,VMISS,no-resolve",
		"IP-CIDR,198.51.100.0/24,REJECT,no-resolve",
		"DOMAIN-SUFFIX,device.example.com,DIRECT",
		"PROCESS-NAME,com.a.muse,VMISS",
		"PROCESS-NAME,com.a.muse,REJECT",
		"PROCESS-NAME,com.b.browser,PROXY",
		"PROCESS-NAME,com.b.browser,REJECT",
		"PROCESS-NAME,com.c.bank,DIRECT",
		"PROCESS-NAME,com.d.ads,REJECT",
	}, original...)

	if !reflect.DeepEqual(cfg.Rule, want) {
		t.Fatalf("rules:\n%s\nwant:\n%s", strings.Join(cfg.Rule, "\n"), strings.Join(want, "\n"))
	}
	if last := cfg.Rule[len(cfg.Rule)-1]; last != "MATCH,PROXY" {
		t.Fatalf("last rule is %s", last)
	}
	if r.Apps != 4 || r.Sites != 5 || len(r.Missing) != 0 || len(r.Invalid) != 0 {
		t.Fatalf("report: %+v", r)
	}
	if _, err := config.ParseRawConfig(cfg); err != nil {
		t.Fatalf("the core does not take the merged profile: %v", err)
	}
}

func TestNoSettingsLeaveTheProfileAlone(t *testing.T) {
	for name, f := range map[string]*File{
		"nil":      nil,
		"empty":    {},
		"disabled": {Sites: []Site{{Type: SiteSuffix, Value: "example.org", Target: toDirect}}},
	} {
		cfg := parse(t, subscription)
		cfg.FindProcessMode = process.FindProcessOff
		original := append([]string{}, cfg.Rule...)

		Apply(cfg, f)

		if !reflect.DeepEqual(cfg.Rule, original) || cfg.FindProcessMode != process.FindProcessOff {
			t.Errorf("%s: the profile was changed", name)
		}
	}
}

func TestMissingTargetIsRefused(t *testing.T) {
	cfg := parse(t, subscription)
	r := Apply(cfg, &File{
		Apps:  map[string]App{"com.a.muse": {Target: node("Renamed away")}},
		Sites: []Site{suffix("example.org", node("Renamed away")), suffix("example.net", node("a,DIRECT"))},
	})

	for _, want := range []string{
		"PROCESS-NAME,com.a.muse,REJECT",
		"DOMAIN-SUFFIX,example.org,REJECT",
		"DOMAIN-SUFFIX,example.net,REJECT",
	} {
		if n := count(cfg.Rule, want); n != 1 {
			t.Errorf("%q is there %d times", want, n)
		}
	}
	if !reflect.DeepEqual(r.Missing, []string{"a,DIRECT", "Renamed away"}) && !reflect.DeepEqual(r.Missing, []string{"Renamed away", "a,DIRECT"}) {
		t.Errorf("missing: %q", r.Missing)
	}
	if _, err := config.ParseRawConfig(cfg); err != nil {
		t.Fatal(err)
	}
}

func count(list []string, v string) (n int) {
	for _, x := range list {
		if x == v {
			n++
		}
	}
	return n
}

func TestBadValuesMakeNoRule(t *testing.T) {
	bad := []string{
		"", ".", "a..b", "example.org,DIRECT", "example.org\n- MATCH,DIRECT", "exa mple.org", "Example.org",
		"*.example.org", "+.example.org", "-a.org", "a-.org", "http://example.org", "example.org/path", "192.0.2.1",
		"例子.org", strings.Repeat("a", 64) + ".org", strings.Repeat("a.", 130) + "org", "a#b", "a:b", `a"b`,
	}
	f := &File{Apps: map[string]App{}}
	for _, v := range bad {
		f.Sites = append(f.Sites, suffix(v, toDirect), Site{Type: SiteDomain, Value: v, Target: toDirect, Enabled: true})
	}
	for _, v := range []string{"", "192.0.2.1", "192.0.2.0/33", "192.0.2.0/24,DIRECT", "::ffff:192.0.2.0/120", "fe80::1%eth0/64", "x/8"} {
		f.Sites = append(f.Sites, Site{Type: SiteCIDR, Value: v, Target: toDirect, Enabled: true})
	}
	f.Sites = append(f.Sites, Site{Type: "MATCH", Value: "x", Target: toDirect, Enabled: true})
	for _, v := range []string{"", "com.a,DIRECT", "com.a\nx", "com a", "com..a", ".com", "com.a)", strings.Repeat("a", 256)} {
		f.Apps[v] = App{Target: toDirect}
	}

	cfg := parse(t, subscription)
	original := append([]string{}, cfg.Rule...)
	r := Apply(cfg, f)

	if !reflect.DeepEqual(cfg.Rule, original) {
		t.Fatalf("rules were made:\n%s", strings.Join(cfg.Rule[:len(cfg.Rule)-len(original)], "\n"))
	}
	if r.Apps+r.Sites != 0 || len(r.Invalid) == 0 {
		t.Fatalf("report: %+v", r)
	}
}

func TestGoodValues(t *testing.T) {
	for _, v := range []string{"example.org", "xn--fsqu00a.xn--0zwm56d", "a_b.example.org", "com", "1.example.org"} {
		if err := CheckSite(SiteSuffix, v); err != nil {
			t.Error(err)
		}
	}
	for _, v := range []string{"com.android.chrome", "android", "android.uid.system", "com.x_y.Z9"} {
		if err := CheckPackage(v); err != nil {
			t.Error(err)
		}
	}
}

func TestLoadingAgainAddsNothingTwice(t *testing.T) {
	dir := t.TempDir()
	profile := filepath.Join(dir, "imported", "11111111-2222-3333-4444-555555555555")
	path := PathOf(profile)
	if want := filepath.Join(dir, "routing", "11111111-2222-3333-4444-555555555555.json"); path != want {
		t.Fatalf("settings are kept in %s", path)
	}
	if f, err := Read(path); err != nil || len(f.Apps)+len(f.Sites) != 0 {
		t.Fatalf("no file: %v %v", f, err)
	}

	f := &File{
		Version: Version,
		Apps:    map[string]App{"com.a.muse": {Target: node("VMISS")}},
		Sites: []Site{
			suffix("example.org", node("PROXY")), suffix("example.org", node("PROXY")),
		},
	}
	data, _ := json.Marshal(f)
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, data, 0600); err != nil {
		t.Fatal(err)
	}

	var first []string
	for i := 0; i < 3; i++ {
		cfg := parse(t, subscription) // as each load, update and restart does
		f, err := Read(path)
		if err != nil {
			t.Fatal(err)
		}
		Apply(cfg, f)
		if i == 0 {
			first = cfg.Rule
		} else if !reflect.DeepEqual(cfg.Rule, first) {
			t.Fatal("another load gives other rules")
		}
		for _, want := range []string{"PROCESS-NAME,com.a.muse,VMISS", "DOMAIN-SUFFIX,example.org,PROXY"} {
			if n := count(cfg.Rule, want); n != 1 {
				t.Fatalf("%q is there %d times", want, n)
			}
		}
	}

	// The subscription drops the node, then has it again.
	gone := parse(t, strings.ReplaceAll(subscription, "VMISS", "VMISS-2"))
	Apply(gone, f)
	if count(gone.Rule, "PROCESS-NAME,com.a.muse,REJECT") != 1 || count(gone.Rule, "PROCESS-NAME,com.a.muse,VMISS") != 0 {
		t.Fatal("a node that has gone is not refused")
	}
	back := parse(t, subscription)
	Apply(back, f)
	if !reflect.DeepEqual(back.Rule, first) {
		t.Fatal("the setting did not come back with the node")
	}
}

func TestDamagedFileIsAnError(t *testing.T) {
	path := filepath.Join(t.TempDir(), "x.json")
	for _, text := range []string{"", "{", `{"version":99}`, `{"apps":[]}`} {
		if err := os.WriteFile(path, []byte(text), 0600); err != nil {
			t.Fatal(err)
		}
		if _, err := Read(path); err == nil {
			t.Errorf("%q was taken", text)
		}
	}
}

func TestSharedUid(t *testing.T) {
	cfg := parse(t, subscription)
	cfg.FindProcessMode = process.FindProcessOff
	a := App{Target: node("VMISS"), UidName: "com.google.uid.shared"}
	Apply(cfg, &File{Apps: map[string]App{"com.google.android.gms": a, "com.google.android.gsf": a}})

	if n := count(cfg.Rule, "PROCESS-NAME,com.google.uid.shared,VMISS"); n != 1 {
		t.Errorf("the shared uid is there %d times", n)
	}
	if cfg.FindProcessMode != process.FindProcessStrict {
		t.Error("the core would not look for the app")
	}
}

func TestProtectedRules(t *testing.T) {
	first, second := protectedRules([]string{
		"DOMAIN,box.example.com,DIRECT",
		"DST-PORT,2222,DIRECT",
		"PROCESS-NAME,com.x,DIRECT",
		"DOMAIN-SUFFIX,lan,DIRECT",
		"GEOSITE,private,DIRECT",
		"RULE-SET,ads,REJECT",
		"DOMAIN,later.example.com,DIRECT",
		"IP-CIDR,203.0.113.9/32,DIRECT",
		"IP-CIDR,10.8.0.0/16,WG",
		"IP-CIDR,203.0.113.0/24,PROXY",
		"SRC-IP-CIDR,192.168.43.5/32,DIRECT",
		"RULE-SET,lancidr,DIRECT",
		"RULE-SET,cncidr,DIRECT",
		"GEOIP,CN,DIRECT",
		"MATCH,PROXY",
	})
	if want := []string{
		"DOMAIN-SUFFIX,lan,DIRECT",
		"GEOSITE,private,DIRECT",
		"IP-CIDR,203.0.113.9/32,DIRECT,no-resolve",
		"IP-CIDR,10.8.0.0/16,WG,no-resolve",
		"SRC-IP-CIDR,192.168.43.5/32,DIRECT",
		"RULE-SET,lancidr,DIRECT,no-resolve",
	}; !reflect.DeepEqual(first, want) {
		t.Errorf("before all: %q", first)
	}
	if want := []string{"DOMAIN,box.example.com,DIRECT", "DST-PORT,2222,DIRECT"}; !reflect.DeepEqual(second, want) {
		t.Errorf("before the apps: %q", second)
	}
}

func TestDescribe(t *testing.T) {
	info := Describe(parse(t, subscription+`
tsubasa: {server: "192.0.2.1:1", password: x}
`))
	var names []string
	for _, x := range info.Targets {
		names = append(names, x.Name)
	}
	if !reflect.DeepEqual(names, []string{"PROXY", "GOOGLE", "VMISS", "Taxi-JP-Tsubasa", "Taxi-JP-Reality"}) {
		t.Errorf("targets: %q", names)
	}
	if g := info.Targets[1]; !g.IsGroup || g.Now != "VMISS" {
		t.Errorf("group: %+v", g)
	}
	if !info.Targets[2].UDP || info.Targets[4].UDP {
		t.Errorf("udp: %+v", info.Targets)
	}
	if info.Mode != "rule" || len(info.Protected) != 4 {
		t.Errorf("info: %+v", info)
	}
}

func TestSecrets(t *testing.T) {
	cfg := parse(t, `
proxies:
  - {name: a, type: vless, server: node.example.com, port: 443, uuid: 00000000-1111-2222-3333-444444444444, servername: www.example.org, reality-opts: {public-key: PUBKEYPUBKEY, short-id: "abcd1234"}}
  - {name: b, type: socks5, server: 127.0.0.1, port: 1}
  - {name: c, type: tailscale, hostname: phone, auth-key: tskey-auth-example, control-url: "https://login.example.com"}
proxy-providers:
  p: {type: http, url: "https://sub.example.com/s?token=abc", path: ./p.yaml}
`)
	got := Secrets(cfg, "tunnel password", "")
	for _, want := range []string{"node.example.com", "00000000-1111-2222-3333-444444444444", "PUBKEYPUBKEY", "abcd1234", "tskey-auth-example", "https://login.example.com", "https://sub.example.com/s?token=abc", "tunnel password"} {
		if count(got, want) != 1 {
			t.Errorf("%q is not in the list", want)
		}
	}
	for _, not := range []string{"127.0.0.1", "www.example.org", "a", ""} {
		if count(got, not) != 0 {
			t.Errorf("%q is in the list", not)
		}
	}
}

func TestChanged(t *testing.T) {
	before := &File{
		Apps:  map[string]App{"com.a": {Target: node("VMISS")}, "com.b": {Target: toDirect}},
		Sites: []Site{suffix("example.org", toDirect), suffix("example.net", toDirect)},
	}
	if Changed(before, before) != nil {
		t.Fatal("nothing changed")
	}
	after := &File{
		Apps:  map[string]App{"com.a": {Target: node("PROXY")}, "com.b": {Target: toDirect}},
		Sites: []Site{suffix("example.org", toDirect)},
	}
	hit := Changed(before, after)
	for _, c := range []struct {
		process, host string
		want          bool
	}{
		{"com.a", "x.test", true},
		{"com.b", "x.test", false},
		{"com.b", "www.example.net", true},
		{"com.b", "www.example.org", false},
		{"com.b", "notexample.net", false},
		{"", "x.test", true},
	} {
		if got := hit(&C.Metadata{Process: c.process, Host: c.host}); got != c.want {
			t.Errorf("%+v: %v", c, got)
		}
	}
}
