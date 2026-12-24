package routing

import (
	"io"
	"net"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel"

	view "cfa/native/tunnel"
)

// open starts a connection and leaves it open: the phone does not take the
// answer yet.
func (w *world) open(app, dst string) (net.Conn, *view.Connection) {
	w.t.Helper()
	before := map[string]bool{}
	for _, c := range view.QueryConnections() {
		before[c.ID] = true
	}
	m, _ := w.metadata(C.TCP, app, dst)
	phone, core := net.Pipe()
	w.t.Cleanup(func() { _ = phone.Close() })
	go tunnel.Tunnel.HandleTCPConn(core, m)
	_ = phone.SetDeadline(time.Now().Add(5 * time.Second))
	_, _ = phone.Write([]byte("hello"))
	for deadline := time.Now().Add(5 * time.Second); time.Now().Before(deadline); time.Sleep(5 * time.Millisecond) {
		// The newest comes first.
		if list := view.QueryConnections(); len(list) > 0 && !before[list[0].ID] {
			return phone, list[0]
		}
	}
	w.t.Fatalf("%s to %s is not listed", app, dst)
	return nil, nil
}

func TestConnectionsPage(t *testing.T) {
	w := newWorld(t)

	check := func(c *view.Connection, app, host, address, rule, payload, exit, via string) {
		t.Helper()
		if c.App != app || c.Host != host || c.Address != address || c.Rule != rule || c.Payload != payload || c.Exit != exit || c.Via != via {
			t.Errorf("listed as %+v", *c)
		}
		if c.Port != 443 || c.Network != "tcp" || c.Start == 0 {
			t.Errorf("listed as %+v", *c)
		}
	}

	// No rule asks for the app here, yet the page names it.
	w.load(&File{})
	_, c := w.open("com.example.muse", "www.example.org:443")
	check(c, "com.example.muse", "www.example.org", "", "Match", "", "Taxi-JP-Tsubasa", "PROXY")

	_, c = w.open("", "192.0.2.9:443")
	check(c, "", "", "192.0.2.9", "Match", "", "Taxi-JP-Tsubasa", "PROXY")

	w.load(&File{
		Apps:  map[string]App{"com.example.muse": {Target: Target{Type: TargetProxy, Name: "VMISS"}}},
		Sites: []Site{{Type: SiteSuffix, Value: "video.example", Target: Target{Type: TargetProxy, Name: "Taxi-JP-Reality"}, Enabled: true}},
	})
	_, c = w.open("com.example.muse", "www.example.org:443")
	check(c, "com.example.muse", "www.example.org", "", "ProcessName", "com.example.muse", "VMISS", "")

	phone, c := w.open("com.example.muse", "cdn.video.example:443")
	check(c, "com.example.muse", "cdn.video.example", "", "DomainSuffix", "video.example", "Taxi-JP-Reality", "")

	view.CloseConnection(c.ID)
	if _, err := io.ReadAll(phone); err != nil {
		t.Errorf("still open: %v", err)
	}
	for _, other := range view.QueryConnections() {
		if other.ID == c.ID {
			t.Error("still listed")
		}
	}
	view.CloseConnection("not there")
}
