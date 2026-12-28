package tsubasa

import (
	"bufio"
	"fmt"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"cfa/native/app"
	"cfa/native/tsubasa/exittest"

	"github.com/metacubex/mihomo/log"
)

func specOf(e *exittest.Exit, name, listen string) *Spec {
	return &Spec{Name: name, Server: e.Addr, Password: e.Password, Listen: listen, Config: e.Config}
}

// open makes a connection through the proxy at listen, as the core does.
func open(listen string) (net.Conn, error) {
	c, err := net.DialTimeout("tcp", listen, 2*time.Second)
	if err != nil {
		return nil, err
	}
	_ = c.SetDeadline(time.Now().Add(12 * time.Second))
	fmt.Fprintf(c, "CONNECT 192.0.2.80:443 HTTP/1.1\r\n\r\n")
	r := bufio.NewReader(c)
	status, err := r.ReadString('\n')
	if err == nil && !strings.Contains(status, "200") {
		err = fmt.Errorf("%q", status)
	}
	if err == nil {
		_, err = r.ReadString('\n')
	}
	if err != nil {
		c.Close()
		return nil, err
	}

	return c, nil
}

func say(c net.Conn) (string, error) {
	if _, err := c.Write([]byte("hi")); err != nil {
		return "", err
	}
	buf := make([]byte, 100)
	n, err := c.Read(buf)

	return string(buf[:n]), err
}

func through(listen string) (string, error) {
	c, err := open(listen)
	if err != nil {
		return "", err
	}
	defer c.Close()

	return say(c)
}

// wantThrough allows for a node that is just starting to listen.
func wantThrough(t *testing.T, listen, exit string) {
	t.Helper()
	var got string
	var err error
	for end := time.Now().Add(10 * time.Second); time.Now().Before(end); time.Sleep(50 * time.Millisecond) {
		if got, err = through(listen); err == nil {
			break
		}
	}
	if got != exit+":hi" {
		t.Fatalf("through %s: %q, %v; want %s", listen, got, err, exit)
	}
}

func wantFree(t *testing.T, listen string) {
	t.Helper()
	var err error
	for end := time.Now().Add(8 * time.Second); time.Now().Before(end); time.Sleep(50 * time.Millisecond) {
		var l net.Listener
		if l, err = net.Listen("tcp", listen); err == nil {
			l.Close()
			return
		}
	}
	t.Fatalf("%s is not let go: %v", listen, err)
}

func theNode(name string) *node {
	running.Lock()
	defer running.Unlock()

	return running.nodes[name]
}

// logged collects the core's log.
func logged(t *testing.T) func() string {
	t.Helper()
	sub := log.Subscribe()
	var mu sync.Mutex
	var all []string
	go func() {
		for e := range sub {
			mu.Lock()
			all = append(all, e.Payload)
			mu.Unlock()
		}
	}()
	t.Cleanup(func() { log.UnSubscribe(sub) })

	return func() string {
		time.Sleep(100 * time.Millisecond)
		mu.Lock()
		defer mu.Unlock()

		return strings.Join(all, "\n")
	}
}

func setUp(t *testing.T) (a, b *exittest.Exit, atA, atB string) {
	t.Helper()
	t.Cleanup(func() { Apply(nil) })

	return exittest.Obfs(t, "exit-a"), exittest.Quic(t, "exit-b"), exittest.FreePort(t), exittest.FreePort(t)
}

func TestNodesRunSideBySide(t *testing.T) {
	a, b, atA, atB := setUp(t)
	said := logged(t)
	Apply([]*Spec{specOf(a, "jp", atA), specOf(b, "jp-quic", atB)})
	wantThrough(t, atA, "exit-a")
	wantThrough(t, atB, "exit-b")

	// Both tunnels at once, and back and forth between them.
	x, err := open(atA)
	if err != nil {
		t.Fatal(err)
	}
	defer x.Close()
	y, err := open(atB)
	if err != nil {
		t.Fatal(err)
	}
	defer y.Close()
	for range 5 {
		if got, err := say(x); got != "exit-a:hi" {
			t.Fatalf("%q, %v", got, err)
		}
		if got, err := say(y); got != "exit-b:hi" {
			t.Fatalf("%q, %v", got, err)
		}
	}

	// Which exit, by the log as well; and no password in it.
	text := said()
	for name, e := range map[string]*exittest.Exit{"jp": a, "jp-quic": b} {
		if !strings.Contains(text, "[TSUBASA] "+name+": the tunnel to the exit "+e.Addr+" is up") {
			t.Errorf("the log does not say that %s reached %s:\n%s", name, e.Addr, text)
		}
		if strings.Contains(text, e.Password) {
			t.Errorf("the log has the password of %s", name)
		}
	}
}

func TestApplyTouchesOnlyWhatChanged(t *testing.T) {
	a, b, atA, atB := setUp(t)
	jp, quic := specOf(a, "jp", atA), specOf(b, "jp-quic", atB)
	Apply([]*Spec{jp, quic})
	wantThrough(t, atA, "exit-a")
	kept, err := open(atA)
	if err != nil {
		t.Fatal(err)
	}
	defer kept.Close()
	was := theNode("jp")
	still := func(when string) {
		t.Helper()
		_ = kept.SetDeadline(time.Now().Add(10 * time.Second))
		if got, err := say(kept); got != "exit-a:hi" {
			t.Fatalf("%s: a connection of the other node broke: %q, %v", when, got, err)
		}
		if theNode("jp") != was {
			t.Fatalf("%s: the other node was started again", when)
		}
	}

	quicWas := theNode("jp-quic")
	Apply([]*Spec{specOf(a, "jp", atA), specOf(b, "jp-quic", atB)})
	still("nothing changed")
	if theNode("jp-quic") != quicWas {
		t.Fatal("nothing changed, and a node was started again")
	}

	moved := exittest.FreePort(t)
	Apply([]*Spec{jp, specOf(b, "jp-quic", moved)})
	wantThrough(t, moved, "exit-b")
	wantFree(t, atB)
	still("the second moved to another port")

	Apply([]*Spec{jp})
	wantFree(t, moved)
	still("the second was taken out")

	Apply([]*Spec{jp, quic})
	wantThrough(t, atB, "exit-b")
	still("the second came back")

	// Another node takes the port over at once.
	Apply([]*Spec{jp, specOf(a, "third", atB)})
	wantThrough(t, atB, "exit-a")
	still("the second gave its port to a third")

	Apply(nil)
	wantFree(t, atA)
	wantFree(t, atB)
}

func TestNodesSwapPorts(t *testing.T) {
	a, b, atA, atB := setUp(t)
	said := logged(t)
	for i := range 6 {
		p, q := atA, atB
		if i%2 == 1 {
			p, q = q, p
		}
		Apply([]*Spec{specOf(a, "jp", p), specOf(b, "jp-quic", q)})
		wantThrough(t, p, "exit-a")
		wantThrough(t, q, "exit-b")
	}
	if text := said(); strings.Contains(text, "does not start") {
		t.Errorf("a node did not wait for the port to be let go:\n%s", text)
	}
}

func TestATakenPortStaysWithItsNode(t *testing.T) {
	first := retryFirst
	retryFirst = 200 * time.Millisecond
	a, b, atA, _ := setUp(t)
	t.Cleanup(func() { retryFirst = first })
	said := logged(t)
	other, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer other.Close()
	atB := other.Addr().String()

	Apply([]*Spec{specOf(b, "jp-quic", atB), specOf(a, "jp", atA)})
	wantThrough(t, atA, "exit-a")
	if text := said(); !strings.Contains(text, "[TSUBASA] jp-quic: does not start") || !strings.Contains(text, "in use") {
		t.Fatalf("the log:\n%s", text)
	}
	other.Close()
	wantThrough(t, atB, "exit-b") // by itself, once it can
	wantThrough(t, atA, "exit-a")
}

func TestADeadExitStaysWithItsNode(t *testing.T) {
	a, b, atA, atB := setUp(t)
	bad := specOf(b, "jp-quic", atB)
	bad.Password = "not-the-password"
	Apply([]*Spec{specOf(a, "jp", atA), bad})

	failed := make(chan error, 3)
	for range 3 {
		go func() {
			_, err := through(atB)
			failed <- err
		}()
	}
	for range 10 {
		wantThrough(t, atA, "exit-a")
	}
	for range 3 {
		if err := <-failed; err == nil {
			t.Fatal("a connection by an exit that did not answer")
		}
	}
	wantThrough(t, atA, "exit-a")

	// The other way round.
	wrong := specOf(a, "jp", atA)
	wrong.Password = "not-the-password"
	Apply([]*Spec{wrong, specOf(b, "jp-quic", atB)})
	wantThrough(t, atB, "exit-b")
	if _, err := through(atA); err == nil {
		t.Fatal("a connection by an exit that did not answer")
	}
	wantThrough(t, atB, "exit-b")
}

// What VpnService.protect says decides: a socket it does not take carries
// nothing.
func TestARefusedSocketCarriesNothing(t *testing.T) {
	a, _, atA, _ := setUp(t)
	var allow atomic.Bool
	var asked atomic.Int32
	app.ApplyTunContext(func(int) bool { asked.Add(1); return allow.Load() }, nil)
	t.Cleanup(func() { app.ApplyTunContext(nil, nil) })
	said := logged(t)

	Apply([]*Spec{specOf(a, "jp", atA)})
	time.Sleep(300 * time.Millisecond)
	if asked.Load() != 0 {
		t.Fatal("a node nobody uses opened a socket")
	}
	if got, err := through(atA); err == nil {
		t.Fatalf("%q came through though every socket was refused", got)
	}
	if asked.Load() == 0 || a.Taken.Load() != 0 {
		t.Fatalf("asked %d times, the exit was asked for %d connections", asked.Load(), a.Taken.Load())
	}
	if text := said(); !strings.Contains(text, "[TSUBASA] jp: protect refused") {
		t.Fatalf("the log:\n%s", text)
	}

	allow.Store(true)
	Restart() // the VPN has started
	wantThrough(t, atA, "exit-a")
}

func TestManyChangesAtOnce(t *testing.T) {
	a, b, atA, atB := setUp(t)
	jp, quic := specOf(a, "jp", atA), specOf(b, "jp-quic", atB)
	var wg sync.WaitGroup
	for i := range 4 {
		wg.Go(func() {
			for j := range 40 {
				switch (i + j) % 5 {
				case 0:
					Apply([]*Spec{jp, quic})
				case 1:
					Apply([]*Spec{quic})
				case 2:
					Apply(nil)
				case 3:
					Apply([]*Spec{specOf(a, "jp", atB), specOf(b, "jp-quic", atA)})
				case 4:
					Restart()
				}
				time.Sleep(time.Duration(i) * time.Millisecond)
			}
		})
	}
	wg.Wait()
	Apply([]*Spec{jp, quic})
	wantThrough(t, atA, "exit-a")
	wantThrough(t, atB, "exit-b")
	Apply(nil)
	wantFree(t, atA)
	wantFree(t, atB)
	running.Lock()
	left := len(running.nodes)
	running.Unlock()
	if left != 0 {
		t.Fatalf("%d nodes are left", left)
	}
}

func TestSingleBlockRuns(t *testing.T) {
	a, _, _, _ := setUp(t)
	specs, err := Read(fmt.Appendf(nil, "tsubasa:\n  server: %s\n  password: %s\n  config: |\n    %s\n",
		a.Addr, a.Password, strings.ReplaceAll(a.Config, "\n", "\n    ")), nil)
	if err != nil {
		t.Fatal(err)
	}
	if l, err := net.Listen("tcp", DefaultListen); err != nil {
		t.Skipf("%s is taken here: %v", DefaultListen, err)
	} else {
		l.Close()
	}
	Apply(specs)
	wantThrough(t, DefaultListen, "exit-a")
}

// With the screen off, and on again, the nodes carry what they are given: one
// that is up, one that comes up at rest, one that is started at rest.
func TestNodesAtRest(t *testing.T) {
	a, b, atA, atB := setUp(t)
	t.Cleanup(func() { SetResting(false) })
	Apply([]*Spec{specOf(a, "jp", atA), specOf(b, "jp-quic", atB)})
	wantThrough(t, atA, "exit-a")
	held, err := open(atA)
	if err != nil {
		t.Fatal(err)
	}
	defer held.Close()
	was := theNode("jp")

	SetResting(true)
	time.Sleep(4 * time.Second)
	if got, err := say(held); got != "exit-a:hi" {
		t.Fatalf("a connection that was open: %q, %v", got, err)
	}
	wantThrough(t, atB, "exit-b")
	third := exittest.FreePort(t)
	Apply([]*Spec{specOf(a, "jp", atA), specOf(b, "jp-quic", atB), specOf(a, "third", third)})
	wantThrough(t, third, "exit-a")

	SetResting(false)
	Check()
	time.Sleep(300 * time.Millisecond)
	if got, err := say(held); got != "exit-a:hi" || theNode("jp") != was {
		t.Fatalf("after the screen came on: %q, %v", got, err)
	}
	wantThrough(t, atB, "exit-b")
}
