package tsubasa

import (
	"strings"
	"testing"
)

const two = `
proxies:
  - {name: VMISS, type: socks5, server: 192.0.2.1, port: 1}
tsubasa-nodes:
  - name: Taxi-JP-Tsubasa
    server: 192.0.2.10:15300
    password: hunter2-a
    listen: 127.0.0.1:7899
    config: |
      [fec]
      enabled = true
      [obfs]
      enabled = true
      prefix = "tls"
  - name: Taxi-JP-Tsubasa-QUIC
    server: 192.0.2.10:443
    password: hunter2-b
    listen: 127.0.0.1:7900
    config: |
      tun-addr = "10.43.0.2/24"
      transport = "udp"
      look = "quic"
      look-name = "example.com"
      [fec]
      enabled = true
`

func TestReadTwoNodes(t *testing.T) {
	specs, err := Read([]byte(two), map[string]bool{"VMISS": true})
	if err != nil {
		t.Fatal(err)
	}
	if len(specs) != 2 {
		t.Fatalf("%d nodes", len(specs))
	}
	for i, want := range []struct {
		name string
		port int
	}{{"Taxi-JP-Tsubasa", 7899}, {"Taxi-JP-Tsubasa-QUIC", 7900}} {
		p, err := specs[i].Proxy()
		if err != nil {
			t.Fatal(err)
		}
		if p["name"] != want.name || p["port"] != want.port || p["server"] != "127.0.0.1" || p["type"] != "socks5" || p["udp"] != true {
			t.Errorf("proxy %d: %v", i, p)
		}
	}
	secrets := strings.Join(append(specs[0].Secrets(), specs[1].Secrets()...), " ")
	for _, s := range []string{"hunter2-a", "hunter2-b", "192.0.2.10:15300", "192.0.2.10:443"} {
		if !strings.Contains(secrets, s) {
			t.Errorf("%s is not among the secrets", s)
		}
	}
}

// A password is a text whatever it looks like, and what nodes have in common
// can be said once.
func TestReadTextsAndAnchors(t *testing.T) {
	specs, err := Read([]byte(`
common: &common
  server: 192.0.2.10:15300
  password: 01234
tsubasa-nodes:
  - {<<: *common, name: a, listen: "127.0.0.1:7899"}
  - {<<: *common, name: 2, listen: "[::1]:7900", password: true}
`), nil)
	if err != nil {
		t.Fatal(err)
	}
	if specs[0].Password != "01234" || specs[1].Password != "true" || specs[1].Name != "2" || specs[1].Server != "192.0.2.10:15300" {
		t.Fatalf("%+v, %+v", specs[0], specs[1])
	}
}

func TestReadNothing(t *testing.T) {
	for _, profile := range []string{"mode: rule\n", "tsubasa-nodes:\n", "tsubasa-nodes: []\n", "tsubasa:\n"} {
		if specs, err := Read([]byte(profile), nil); err != nil || len(specs) != 0 {
			t.Errorf("%q: %v, %v", profile, specs, err)
		}
	}
}

func TestReadRefuses(t *testing.T) {
	change := func(from, to string) string {
		if !strings.Contains(two, from) {
			t.Fatalf("%q is not in the profile", from)
		}
		return strings.Replace(two, from, to, 1)
	}
	for name, c := range map[string]struct {
		profile string
		want    []string
	}{
		"both forms":            {two + "tsubasa:\n  server: 192.0.2.10:15300\n  password: hunter2-c\n", []string{"both tsubasa and tsubasa-nodes"}},
		"both, the list empty":  {"tsubasa-nodes: []\ntsubasa:\n  server: 192.0.2.10:15300\n  password: hunter2-c\n", []string{"both"}},
		"not YAML":              {two + "  - name: [\n", []string{"yaml"}},
		"not a list":            {"tsubasa-nodes: hunter2-text\n", []string{"tsubasa-nodes", "list"}},
		"not fields":            {"tsubasa-nodes:\n  - tsubasa://hunter2-uri@192.0.2.10:1\n", []string{"node 1", "fields"}},
		"a field twice":         {change("    listen: 127.0.0.1:7900\n", "    listen: 127.0.0.1:7900\n    password: hunter2-d\n"), []string{"node 2", "fields"}},
		"a field of its own":    {change("    listen: 127.0.0.1:7900\n", "    listen: 127.0.0.1:7900\n    passwd: hunter2-d\n"), []string{"node 2 (", "passwd"}},
		"a field with a list":   {change("password: hunter2-b", "password: [hunter2-b]"), []string{"node 2 (", "password"}},
		"no name":               {change("  - name: Taxi-JP-Tsubasa-QUIC\n    server", "  - server"), []string{"node 2", "name", "missing"}},
		"a name twice":          {change("Taxi-JP-Tsubasa-QUIC", "Taxi-JP-Tsubasa"), []string{"node 2 (Taxi-JP-Tsubasa)", "name", "node 1"}},
		"a name of a proxy":     {change("Taxi-JP-Tsubasa-QUIC", "VMISS"), []string{"node 2 (VMISS)", "name"}},
		"a name of a group":     {change("Taxi-JP-Tsubasa-QUIC", "PROXY"), []string{"node 2 (PROXY)", "name"}},
		"a name of the core":    {change("Taxi-JP-Tsubasa-QUIC", "DIRECT"), []string{"node 2 (DIRECT)", "name"}},
		"no listen":             {change("    listen: 127.0.0.1:7900\n", ""), []string{"node 2 (", "listen", "missing"}},
		"a port twice":          {change("127.0.0.1:7900", "127.0.0.1:7899"), []string{"node 2 (", "listen", "node 1", "7899"}},
		"a port on 127.0.0.2":   {change("127.0.0.1:7900", "127.0.0.2:7899"), []string{"node 2 (", "listen", "7899"}},
		"listen on all":         {change("127.0.0.1:7900", "0.0.0.0:7900"), []string{"node 2 (", "listen", "loopback"}},
		"listen on the network": {change("127.0.0.1:7900", "192.168.1.5:7900"), []string{"node 2 (", "listen", "loopback"}},
		"listen on a name":      {change("127.0.0.1:7900", "localhost:7900"), []string{"node 2 (", "listen", "loopback"}},
		"listen without a port": {change("127.0.0.1:7900", "127.0.0.1"), []string{"node 2 (", "listen"}},
		"listen on port 0":      {change("127.0.0.1:7900", "127.0.0.1:0"), []string{"node 2 (", "listen"}},
		"no server":             {change("    server: 192.0.2.10:443\n", ""), []string{"node 2 (", "server", "missing"}},
		"a server with no port": {change("192.0.2.10:443", "192.0.2.10"), []string{"node 2 (", "server"}},
		"no password":           {change("    password: hunter2-b\n", ""), []string{"node 2 (", "password", "missing"}},
		"settings not TOML":     {change(`look-name = "example.com"`, "hunter2-line"), []string{"node 2 (", "config", "line"}},
		"an open quote":         {change(`look-name = "example.com"`, `look-name = "hunter2-open`), []string{"node 2 (", "config", "line"}},
		"an unknown setting":    {change(`look-name = "example.com"`, `lok-name = "example.com"`), []string{"node 2 (", "config", "lok-name"}},
		"a look with no name":   {change(`look-name = "example.com"`, ""), []string{"node 2 (", "config", "look-name"}},
		"socks-listen":          {change(`look-name = "example.com"`, `socks-listen = "0.0.0.0:1"`), []string{"node 2 (", "config", "socks-listen"}},
		"nodes in the settings": {change(`look-name = "example.com"`, `nodes = ["tsubasa://hunter2-n@192.0.2.1:1#x"]`), []string{"node 2 (", "server is given twice"}},
		"a password twice":      {change(`look-name = "example.com"`, `password = "hunter2-e"`), []string{"node 2 (", "config", "password"}},
	} {
		specs, err := Read([]byte(c.profile), map[string]bool{"VMISS": true, "PROXY": true})
		if err == nil {
			t.Errorf("%s: taken, as %d nodes", name, len(specs))
			continue
		}
		for _, want := range c.want {
			if !strings.Contains(err.Error(), want) {
				t.Errorf("%s: %q does not say %q", name, err, want)
			}
		}
		if strings.Contains(err.Error(), "hunter2") {
			t.Errorf("%s: %q has a password in it", name, err)
		}
	}
}

// The single block is read as it always was: no more is asked of it, and what
// is wrong with its settings does not keep the profile from loading.
func TestReadSingleBlock(t *testing.T) {
	specs, err := Read([]byte("tsubasa:\n  server: 192.0.2.10:15300\n  password: x\n"), map[string]bool{"tsubasa": true})
	if err != nil || len(specs) != 1 {
		t.Fatalf("%v, %v", specs, err)
	}
	p, err := specs[0].Proxy()
	if err != nil || p["name"] != "tsubasa" || p["port"] != 7899 || p["server"] != "127.0.0.1" {
		t.Fatalf("%v, %v", p, err)
	}
	if _, err := Read([]byte("tsubasa:\n  server: 192.0.2.10:15300\n  config: nonsense\n"), nil); err != nil {
		t.Errorf("settings that do not read: %v", err)
	}
	if _, err := Read([]byte("tsubasa:\n  server: 192.0.2.10:15300\n  listen: 0.0.0.0:7899\n"), nil); err == nil || !strings.Contains(err.Error(), "tsubasa.listen") {
		t.Errorf("listening on all: %v", err)
	}
}
