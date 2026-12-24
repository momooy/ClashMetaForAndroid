package config

import (
	"context"
	"fmt"
	"net/netip"
	"os"
	P "path"
	"strings"
	"testing"
	"time"

	"cfa/native/app"
	"cfa/native/routing"
	"cfa/native/tsubasa/exittest"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel"
)

// These load profiles into the real core, with exits that speak the tsubasa
// protocol, and choose nodes in the profile's own group as the app does.

const profile = `
mode: rule
log-level: info
dns: {enable: true, enhanced-mode: fake-ip, nameserver: [127.0.0.1:1], listen: ""}
%s
proxies:
  - {name: VMISS, type: socks5, server: 127.0.0.1, port: 1, udp: true}
  - {name: Taxi-JP-Reality, type: socks5, server: 127.0.0.1, port: 1, udp: true}
proxy-groups:
  - {name: PROXY, type: select, proxies: [%s]}
  - {name: GOOGLE, type: select, proxies: [VMISS, Taxi-JP-Reality]}
rules:
  - MATCH,PROXY
`

func node(e *exittest.Exit, name, listen string) string {
	return fmt.Sprintf("  - name: %s\n    server: %s\n    password: %s\n    listen: %s\n    config: |\n      %s\n",
		name, e.Addr, e.Password, listen, strings.ReplaceAll(strings.TrimSpace(e.Config), "\n", "\n      "))
}

func write(t *testing.T, dir, tsubasa, proxies string) {
	t.Helper()
	if err := os.WriteFile(P.Join(dir, "config.yaml"), fmt.Appendf(nil, profile, tsubasa, proxies), 0600); err != nil {
		t.Fatal(err)
	}
}

func setUp(t *testing.T) (a, b *exittest.Exit, dir string) {
	t.Helper()
	C.SetHomeDir(t.TempDir())
	t.Cleanup(LoadDefault)

	return exittest.Obfs(t, "exit-a"), exittest.Quic(t, "exit-b"), t.TempDir()
}

func choose(t *testing.T, name string) {
	t.Helper()
	group := tunnel.Proxies()["PROXY"].Adapter().(outboundgroup.SelectAble)
	if err := group.Set(name); err != nil {
		t.Fatal(err)
	}
}

// chosen is what answers a connection by what is chosen in the group.
func chosen() (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	c, err := tunnel.Proxies()["PROXY"].DialContext(ctx, &C.Metadata{NetWork: C.TCP, DstIP: netip.MustParseAddr("192.0.2.80"), DstPort: 443})
	if err != nil {
		return "", err
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := c.Write([]byte("hi")); err != nil {
		return "", err
	}
	buf := make([]byte, 100)
	n, err := c.Read(buf)

	return string(buf[:n]), err
}

func wantChosen(t *testing.T, exit string) {
	t.Helper()
	var got string
	var err error
	for range 40 { // a node just loaded takes a moment to listen
		if got, err = chosen(); err == nil {
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	if got != exit+":hi" {
		t.Fatalf("%q, %v; want %s", got, err, exit)
	}
}

func TestTwoNodesInOneProfile(t *testing.T) {
	a, b, dir := setUp(t)
	atA, atB := exittest.FreePort(t), exittest.FreePort(t)
	list := "tsubasa-nodes:\n" + node(a, "Taxi-JP-Tsubasa", atA) + node(b, "Taxi-JP-Tsubasa-QUIC", atB)
	write(t, dir, list, "Taxi-JP-Tsubasa, VMISS, Taxi-JP-Reality, Taxi-JP-Tsubasa-QUIC")
	if err := Load(dir); err != nil {
		t.Fatal(err)
	}

	// One and the other and back, with nothing loaded again.
	for range 3 {
		choose(t, "Taxi-JP-Tsubasa")
		wantChosen(t, "exit-a")
		choose(t, "Taxi-JP-Tsubasa-QUIC")
		wantChosen(t, "exit-b")
	}
	if a.Taken.Load() != 3 || b.Taken.Load() != 3 {
		t.Errorf("the exits were asked for %d and %d connections, want 3 each", a.Taken.Load(), b.Taken.Load())
	}

	// The pages that set apps and sites offer them.
	info, err := QueryRouting(dir)
	if err != nil {
		t.Fatal(err)
	}
	offered := fmt.Sprintf("%+v", *info)
	secrets := strings.Join(QuerySecrets(dir), " ")
	for name, e := range map[string]*exittest.Exit{"Taxi-JP-Tsubasa": a, "Taxi-JP-Tsubasa-QUIC": b} {
		if !strings.Contains(offered, name) {
			t.Errorf("%s is not offered: %s", name, offered)
		}
		if !strings.Contains(secrets, e.Password) || !strings.Contains(secrets, e.Addr) {
			t.Errorf("a shared log would have the password or the address of %s", name)
		}
	}

	// A profile that is wrong anywhere changes nothing of what runs.
	good := list
	for name, bad := range map[string]string{
		"a port twice":    "tsubasa-nodes:\n" + node(a, "Taxi-JP-Tsubasa", atA) + node(b, "Taxi-JP-Tsubasa-QUIC", atA),
		"a proxy's name":  "tsubasa-nodes:\n" + node(a, "Taxi-JP-Tsubasa", atA) + node(b, "VMISS", atB),
		"a group's name":  "tsubasa-nodes:\n" + node(a, "Taxi-JP-Tsubasa", atA) + node(b, "GOOGLE", atB),
		"on the network":  "tsubasa-nodes:\n" + node(a, "Taxi-JP-Tsubasa", "0.0.0.0:7899") + node(b, "Taxi-JP-Tsubasa-QUIC", atB),
		"both forms":      good + "tsubasa: {server: \"192.0.2.10:1\", password: x}\n",
		"not YAML":        good + "  - {",
		"wrong elsewhere": "tsubasa-nodes:\n" + node(b, "Taxi-JP-Tsubasa", atB) + "rule-providers: {x: {type: nothing}}\n",
	} {
		write(t, dir, bad, "Taxi-JP-Tsubasa, VMISS, Taxi-JP-Reality, Taxi-JP-Tsubasa-QUIC")
		if err := Load(dir); err == nil {
			t.Fatalf("%s: loaded", name)
		} else if strings.Contains(err.Error(), a.Password) || strings.Contains(err.Error(), b.Password) {
			t.Errorf("%s: the error has a password in it: %v", name, err)
		}
		choose(t, "Taxi-JP-Tsubasa")
		wantChosen(t, "exit-a")
		choose(t, "Taxi-JP-Tsubasa-QUIC")
		wantChosen(t, "exit-b")
	}

	// A node that is gone fails; it is not sent by another way.
	write(t, dir, "tsubasa-nodes:\n"+node(a, "Taxi-JP-Tsubasa", atA)+strings.Replace(node(b, "Taxi-JP-Tsubasa-QUIC", atB), b.Password, "wrong", 1), "Taxi-JP-Tsubasa-QUIC, Taxi-JP-Tsubasa")
	if err := Load(dir); err != nil {
		t.Fatal(err)
	}
	before := a.Taken.Load()
	if got, err := chosen(); err == nil {
		t.Fatalf("%q by an exit that does not answer", got)
	}
	if a.Taken.Load() != before {
		t.Fatal("it went by the other node")
	}
	choose(t, "Taxi-JP-Tsubasa")
	wantChosen(t, "exit-a")
}

func TestSingleBlockAsBefore(t *testing.T) {
	a, _, dir := setUp(t)
	at := exittest.FreePort(t)
	block := strings.Replace(strings.Replace(node(a, "", at), "  - name: \n", "", 1), "    ", "  ", -1)
	write(t, dir, "tsubasa:\n"+block, "tsubasa, VMISS")
	if err := Load(dir); err != nil {
		t.Fatal(err)
	}
	wantChosen(t, "exit-a")

	// Between the two forms, on the same port.
	write(t, dir, "tsubasa-nodes:\n"+node(a, "jp", at), "jp, VMISS")
	if err := Load(dir); err != nil {
		t.Fatal(err)
	}
	wantChosen(t, "exit-a")

	// A proxy of its name is the profile's own way to the block.
	write(t, dir, "tsubasa:\n  name: VMISS\n  server: 192.0.2.10:1\n  password: x\n", "VMISS")
	cfg, err := UnmarshalAndPatch(dir)
	if err != nil {
		t.Fatal(err)
	}
	if len(cfg.Proxy) != 2 {
		t.Fatalf("%d proxies, want the profile's own 2", len(cfg.Proxy))
	}
}

// The rules page can send an app to the second node.
func TestSecondNodeAsAnAppsExit(t *testing.T) {
	a, b, dir := setUp(t)
	write(t, dir, "tsubasa-nodes:\n"+node(a, "jp", exittest.FreePort(t))+node(b, "jp-quic", exittest.FreePort(t)), "jp, jp-quic")
	cfg, err := UnmarshalAndPatch(dir)
	if err != nil {
		t.Fatal(err)
	}
	report := routing.Apply(cfg, &routing.File{Version: routing.Version, Apps: map[string]routing.App{
		"com.example.app": {Target: routing.Target{Type: "proxy", Name: "jp-quic"}},
	}})
	if report.Apps != 1 || len(report.Invalid) != 0 {
		t.Fatalf("%+v", report)
	}
	if _, err := Parse(cfg); err != nil {
		t.Fatal(err)
	}
}

func TestMain(m *testing.M) {
	app.ApplyTunContext(nil, nil)
	os.Exit(m.Run())
}
