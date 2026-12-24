package routing

import (
	"fmt"
	"io"
	"net"
	"strings"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel"

	view "cfa/native/tunnel"
)

// These run the recorder on the real core, whose log it reads: a new version of
// the core that words it differently fails here.

func eventually[T any](t *testing.T, what string, get func() (T, bool)) T {
	t.Helper()
	for deadline := time.Now().Add(8 * time.Second); ; time.Sleep(20 * time.Millisecond) {
		v, ok := get()
		if ok {
			return v
		}
		if time.Now().After(deadline) {
			t.Fatalf("%s: have %+v", what, v)
		}
	}
}

// closed waits for the history to have a connection of app to port.
func closed(t *testing.T, app string, port int) *view.Connection {
	t.Helper()
	return eventually(t, fmt.Sprintf("%s:%d in the history", app, port), func() (*view.Connection, bool) {
		for _, c := range view.QueryClosedConnections() {
			if c.App == app && c.Port == port {
				return c, true
			}
		}
		return nil, false
	})
}

func TestHistoryKeepsClosedConnections(t *testing.T) {
	w := newWorld(t)
	w.load(&File{Apps: map[string]App{"com.example.muse": {Target: Target{Type: TargetProxy, Name: "VMISS"}}}})

	before := time.Now().UnixMilli()
	if answer, _ := w.tcp("com.example.muse", "www.example.org:4001"); answer != "VMISS" {
		t.Fatalf("answered by %q", answer)
	}

	c := closed(t, "com.example.muse", 4001)
	if c.Host != "www.example.org" || c.Exit != "VMISS" || c.Rule != "ProcessName" || c.Network != "tcp" || c.Error != "" || c.Count != 0 {
		t.Errorf("kept as %+v", *c)
	}
	if c.Start < before || c.End < c.Start || c.End > time.Now().UnixMilli() {
		t.Errorf("from %d to %d", c.Start, c.End)
	}
	eventually(t, "the counters", func() (*view.Connection, bool) {
		c := closed(t, "com.example.muse", 4001)
		return c, c.Upload == int64(len("hello")) && c.Download == int64(len("VMISS"))
	})
	for _, open := range view.QueryConnections() {
		if open.ID == c.ID {
			t.Error("listed as open too")
		}
	}
}

// The core dials directly and is refused, as when a server is down.
func TestHistoryKeepsFailures(t *testing.T) {
	w := newWorld(t)
	w.load(&File{Apps: map[string]App{"com.example.direct": {Target: Target{Type: TargetDirect}}}})

	for range 2 {
		m, _ := w.metadata(C.TCP, "com.example.direct", "www.example.org:4002")
		phone, core := net.Pipe()
		go tunnel.Tunnel.HandleTCPConn(core, m)
		_ = phone.SetDeadline(time.Now().Add(8 * time.Second))
		_, _ = io.ReadAll(phone)
	}

	c := eventually(t, "both failures in one entry", func() (*view.Connection, bool) {
		c := closed(t, "com.example.direct", 4002)
		return c, c.Count == 2
	})
	if c.Host != "www.example.org" || c.Exit != "DIRECT" || c.Via != "" || c.Rule != "ProcessName" || c.Payload != "com.example.direct" {
		t.Errorf("kept as %+v", *c)
	}
	if !strings.Contains(c.Error, "left the phone directly") {
		t.Errorf("the reason is %q", c.Error)
	}
}

func TestHistoryNamesTheNodeOfAGroup(t *testing.T) {
	w := newWorld(t)
	w.jp.port = 1 // nobody listens there
	w.load(&File{})

	m, _ := w.metadata(C.TCP, "com.example.group", "www.example.org:4003")
	phone, core := net.Pipe()
	go tunnel.Tunnel.HandleTCPConn(core, m)
	_ = phone.SetDeadline(time.Now().Add(8 * time.Second))
	_, _ = phone.Write([]byte("hello"))

	c := closed(t, "", 4003) // no rule asks for the app, and the log has none
	if c.Exit != "Taxi-JP-Tsubasa" || c.Via != "PROXY" || c.Rule != "Match" || !strings.Contains(c.Error, "refused") {
		t.Errorf("kept as %+v", *c)
	}
}

func TestHistoryKeepsRejections(t *testing.T) {
	w := newWorld(t)
	w.load(&File{Apps: map[string]App{"com.example.blocked": {Target: Target{Type: TargetReject}}}})
	view.TakeUsage()

	for range 3 {
		w.tcp("com.example.blocked", "ads.example.org:4004")
	}
	c := eventually(t, "three rejections in one entry", func() (*view.Connection, bool) {
		c := closed(t, "com.example.blocked", 4004)
		return c, c.Count == 3
	})
	if c.Exit != "REJECT" || c.Error != "" || c.Host != "ads.example.org" {
		t.Errorf("kept as %+v", *c)
	}
	n := 0
	for _, c := range view.QueryClosedConnections() {
		if c.Port == 4004 {
			n++
		}
	}
	if n != 1 {
		t.Errorf("%d entries", n)
	}
	for _, u := range view.TakeUsage() {
		if strings.HasPrefix(u.Node, "REJECT") {
			t.Errorf("counted as traffic: %+v", *u)
		}
	}
}

func TestHistoryHasALimit(t *testing.T) {
	w := newWorld(t)
	w.load(&File{})

	for i := range 530 {
		m, _ := w.metadata(C.TCP, "com.example.many", fmt.Sprintf("192.0.2.1:%d", 10000+i))
		phone, core := net.Pipe()
		go tunnel.Tunnel.HandleTCPConn(core, m)
		_ = phone.SetDeadline(time.Now().Add(5 * time.Second))
		_, _ = phone.Write([]byte("hello"))
		_, _ = io.ReadAll(phone)
	}
	last := closed(t, "com.example.many", 10529)
	list := view.QueryClosedConnections()
	if len(list) != 500 {
		t.Errorf("%d kept", len(list))
	}
	if list[0].End < last.End {
		t.Error("the newest is not the first")
	}
}

func TestUsageAddsUp(t *testing.T) {
	w := newWorld(t)
	w.load(&File{Apps: map[string]App{
		"com.example.muse":   {Target: Target{Type: TargetProxy, Name: "VMISS"}},
		"com.example.direct": {Target: Target{Type: TargetDirect}},
	}})
	view.TakeUsage()

	const each = 40
	total := map[string]view.Usage{}
	take := func() {
		for _, u := range view.TakeUsage() {
			sum := total[u.Node+" "+u.App]
			sum.Upload += u.Upload
			sum.Download += u.Download
			total[u.Node+" "+u.App] = sum
		}
	}

	// Taken from the side all along, as the app does: nothing counts twice, and
	// short connections are not missed.
	stop, done := make(chan struct{}), make(chan struct{})
	go func() {
		defer close(done)
		for {
			select {
			case <-stop:
				return
			case <-time.After(7 * time.Millisecond):
				take()
			}
		}
	}()
	for range each {
		w.tcp("com.example.muse", "www.example.org:443")
		w.tcp("com.example.other", "www.example.org:443")
	}
	time.Sleep(200 * time.Millisecond)
	close(stop)
	<-done
	take()
	take() // the last bytes of those that had just ended

	for key, answer := range map[string]string{
		"VMISS com.example.muse":            "VMISS",
		"Taxi-JP-Tsubasa com.example.other": "Taxi-JP-Tsubasa",
	} {
		want := view.Usage{Upload: each * int64(len("hello")), Download: each * int64(len(answer))}
		if total[key] != want {
			t.Errorf("%s: %+v, want %+v (all: %+v)", key, total[key], want, total)
		}
	}
	if len(total) != 2 {
		t.Errorf("more than was sent: %+v", total)
	}

	view.TakeUsage()
	if again := view.TakeUsage(); len(again) != 0 {
		t.Errorf("handed over twice: %+v", *again[0])
	}
}

// Traffic of a connection that stays open counts as it goes.
func TestUsageOfAnOpenConnection(t *testing.T) {
	w := newWorld(t)
	w.load(&File{})
	view.TakeUsage()

	phone, _ := w.open("com.example.long", "www.example.org:443")
	up := int64(0)
	collect := func() {
		for _, u := range view.TakeUsage() {
			if u.App == "com.example.long" {
				up += u.Upload
			}
		}
	}
	eventually(t, "the first bytes", func() (int64, bool) { collect(); return up, up == 5 })
	_ = phone
	eventually(t, "the same after another look", func() (int64, bool) { collect(); return up, up == 5 })
}
