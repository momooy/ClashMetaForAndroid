package tailnet

import (
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/tunnel"
)

const profile = `
mode: rule
log-level: silent
dns: {enable: false}
proxies:
  - {name: home, type: tailscale, hostname: phone, control-url: "%s"}
  - {name: plain, type: socks5, server: 127.0.0.1, port: 9}
proxy-groups:
  - {name: PROXY, type: select, proxies: [home, plain]}
rules:
  - IP-CIDR,100.64.0.0/10,home,no-resolve
  - MATCH,DIRECT
`

func load(t *testing.T, text string) {
	t.Helper()
	raw, err := config.UnmarshalRawConfig([]byte(text))
	if err != nil {
		t.Fatal(err)
	}
	c, err := config.ParseRawConfig(raw)
	if err != nil {
		t.Fatal(err)
	}
	executor.ApplyConfig(c, true)
	Apply(c.Proxies)
	runtime.GC()
}

func wait(t *testing.T, what string, within time.Duration, ok func() bool) {
	t.Helper()
	for end := time.Now().Add(within); time.Now().Before(end); time.Sleep(50 * time.Millisecond) {
		if ok() {
			return
		}
	}
	t.Fatalf("not within %v: %s; waiting for a login: %v", within, what, Logins())
}

// temp is a directory that a node may still write to as it closes.
func temp(t *testing.T) string {
	dir, err := os.MkdirTemp("", "tailnet")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.RemoveAll(dir) })
	return dir
}

// The core's own fields are still where they are looked for.
func TestReachesTheServer(t *testing.T) {
	C.SetHomeDir(temp(t))
	load(t, fmt.Sprintf(profile, "http://127.0.0.1:1"))
	defer load(t, "log-level: silent")

	node := inner(tunnel.Proxies()["home"])
	if node == nil {
		t.Fatal("the node is not found in its wrappers")
	}
	if server := serverOf(node); server == nil || server.Hostname != "phone" {
		t.Fatalf("not its server: %v", server)
	}
	if inner(tunnel.Proxies()["plain"]) != nil || inner(tunnel.Proxies()["PROXY"]) != nil {
		t.Fatal("others are taken for one")
	}
	if loggedIn(node) {
		t.Fatal("logged in with nothing on the disk")
	}
}

// The whole of it with tailscale's own server for tests, where there is one
// (.github/e2e/tailnet-control, named by TAILNET_CONTROL).
func TestLogin(t *testing.T) {
	bin := os.Getenv("TAILNET_CONTROL")
	if bin == "" {
		t.Skip("no TAILNET_CONTROL")
	}
	const at = "127.0.0.1:18900"
	control := exec.Command(bin, "-listen", at, "-base", "http://"+at)
	if err := control.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() { _ = control.Process.Kill(); _ = control.Wait() }()
	get := func(url string) string {
		r, err := http.Get(url)
		if err != nil {
			return err.Error()
		}
		defer r.Body.Close()
		b, _ := io.ReadAll(r.Body)
		return string(b)
	}
	wait(t, "the control server", 5*time.Second, func() bool { return strings.HasPrefix(get("http://"+at+"/test/nodes"), "0") })

	home := temp(t)
	C.SetHomeDir(home)
	text := fmt.Sprintf(profile, "http://"+at)

	told := make(chan []Login, 16)
	go Watch(func(l []Login) bool { told <- l; return true })
	if l := <-told; len(l) != 0 {
		t.Fatalf("a login before there is a node: %v", l)
	}

	// Never logged in: the link is there with nobody having used the node.
	load(t, text)
	defer load(t, "log-level: silent")
	wait(t, "a link", 15*time.Second, func() bool { return len(Logins()) == 1 })
	first := Logins()[0]
	if !Waits("home") || Waits("plain") {
		t.Fatal("the wrong one waits")
	}
	if first.Name != "home" || !strings.HasPrefix(first.URL, "http://"+at+"/auth/") {
		t.Fatalf("%+v", first)
	}
	if l := <-told; !slices.Equal(l, []Login{first}) {
		t.Fatalf("told %v", l)
	}

	// Loaded again before the login, as an update of the subscription does.
	load(t, text)
	wait(t, "a link again", 15*time.Second, func() bool { return len(Logins()) == 1 })

	if a := get(Logins()[0].URL); !strings.Contains(a, "true") {
		t.Fatalf("the login: %s", a)
	}
	wait(t, "no link after the login", 15*time.Second, func() bool { return len(Logins()) == 0 })
	if !loggedIn(inner(tunnel.Proxies()["home"])) {
		state, _ := os.ReadFile(filepath.Join(home, "tailscale", "tailscaled.state"))
		t.Fatalf("the login is not seen in %s", state)
	}
	asked := get("http://" + at + "/test/nodes")

	// It lasts: the profile loaded again, and the node used.
	load(t, text)
	node := inner(tunnel.Proxies()["home"])
	if !loggedIn(node) {
		t.Fatal("asked to log in again")
	}
	start(node)
	time.Sleep(3 * time.Second)
	if l := Logins(); len(l) != 0 {
		t.Fatalf("asked to log in again: %v", l)
	}
	t.Logf("nodes and registrations: %s then %s", asked, get("http://"+at+"/test/nodes"))

	// The login ends while the node runs, as it does after half a year.
	get("http://" + at + "/test/expire")
	wait(t, "a link when the login has ended", 30*time.Second, func() bool { return len(Logins()) == 1 })
	get(Logins()[0].URL)
	wait(t, "no link after the second login", 15*time.Second, func() bool { return len(Logins()) == 0 })
	time.Sleep(3 * time.Second) // until its new key is in use
	get("http://" + at + "/test/expire")
	wait(t, "a link when that has ended too", 30*time.Second, func() bool { return len(Logins()) == 1 })

	// The node leaves the profile, and its link goes with it.
	load(t, "log-level: silent")
	if l := Logins(); len(l) != 0 {
		t.Fatalf("a link without a node: %v", l)
	}
}
