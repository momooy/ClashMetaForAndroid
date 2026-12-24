package routing

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/component/process"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"

	"github.com/miekg/dns"
)

// These tests run the merged rules in the real core: connections go in as the
// VPN hands them over, with the app's name found by the same hook the phone
// uses, and come out at small SOCKS5 servers standing in for the nodes. What
// matched is read from the core's own log, as a user would.

// exit is a node: it answers every connection and packet with its own name.
type exit struct {
	name string
	port int
	mu   sync.Mutex
	got  []string // "tcp domain example.org:443"
}

func newExit(t *testing.T, name string) *exit {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = l.Close() })
	e := &exit{name: name, port: l.Addr().(*net.TCPAddr).Port}
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			go e.serve(c)
		}
	}()
	return e
}

func (e *exit) note(s string) {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.got = append(e.got, s)
}

func (e *exit) seen() []string {
	e.mu.Lock()
	defer e.mu.Unlock()
	return append([]string{}, e.got...)
}

func readAddr(r io.Reader) (string, error) {
	var typ [1]byte
	if _, err := io.ReadFull(r, typ[:]); err != nil {
		return "", err
	}
	n, kind := 0, "ip"
	switch typ[0] {
	case 1:
		n = 4
	case 4:
		n = 16
	case 3:
		var l [1]byte
		if _, err := io.ReadFull(r, l[:]); err != nil {
			return "", err
		}
		n, kind = int(l[0]), "domain"
	default:
		return "", errors.New("address type")
	}
	b := make([]byte, n+2)
	if _, err := io.ReadFull(r, b); err != nil {
		return "", err
	}
	host := string(b[:n])
	if kind == "ip" {
		host = net.IP(b[:n]).String()
	}
	return kind + " " + net.JoinHostPort(host, strconv.Itoa(int(binary.BigEndian.Uint16(b[n:])))), nil
}

func (e *exit) serve(c net.Conn) {
	defer c.Close()
	head := make([]byte, 2)
	if _, err := io.ReadFull(c, head); err != nil {
		return
	}
	_, _ = io.ReadFull(c, make([]byte, head[1]))
	_, _ = c.Write([]byte{5, 0})
	req := make([]byte, 3)
	if _, err := io.ReadFull(c, req); err != nil {
		return
	}
	addr, err := readAddr(c)
	if err != nil {
		return
	}
	if req[1] == 1 {
		e.note("tcp " + addr)
		_, _ = c.Write([]byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0})
		_, _ = c.Write([]byte(e.name))
		time.Sleep(3 * time.Millisecond) // no real node is nearer than that
		return
	}

	u, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return
	}
	defer u.Close()
	port := u.LocalAddr().(*net.UDPAddr).Port
	_, _ = c.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, byte(port >> 8), byte(port)})
	go func() {
		b := make([]byte, 2048)
		for {
			n, from, err := u.ReadFromUDP(b)
			if err != nil {
				return
			}
			r := strings.NewReader(string(b[3:n]))
			if addr, err := readAddr(r); err == nil {
				e.note("udp " + addr)
				_, _ = u.WriteToUDP(append(append([]byte{}, b[:n-r.Len()]...), e.name...), from)
			}
		}
	}()
	_, _ = io.Copy(io.Discard, c)
}

// newDNS answers every name with one address.
func newDNS(t *testing.T) string {
	t.Helper()
	pc, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	s := &dns.Server{PacketConn: pc, Handler: dns.HandlerFunc(func(w dns.ResponseWriter, q *dns.Msg) {
		a := (&dns.Msg{}).SetReply(q)
		if q.Question[0].Qtype == dns.TypeA {
			a.Answer = []dns.RR{&dns.A{Hdr: dns.RR_Header{Name: q.Question[0].Name, Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 60}, A: net.IPv4(192, 0, 2, 99)}}
		}
		_ = w.WriteMsg(a)
	})}
	go func() { _ = s.ActivateAndServe() }()
	t.Cleanup(func() { _ = s.Shutdown() })
	return pc.LocalAddr().String()
}

type world struct {
	t                  *testing.T
	vmiss, jp, reality *exit
	dns                string
	lines              chan string
	nextPort           int
}

var (
	ownersMu sync.Mutex
	owners   = map[int]string{} // the app behind a source port
)

const phoneProfile = `
mode: rule
log-level: info
ipv6: true
find-process-mode: "off"
dns:
  enable: true
  enhanced-mode: fake-ip
  fake-ip-range: 28.0.0.0/8
  nameserver: ["%s"]
proxies:
  - {name: VMISS, type: socks5, server: 127.0.0.1, port: %d, udp: true}
  - {name: Taxi-JP-Tsubasa, type: socks5, server: 127.0.0.1, port: %d, udp: true}
  - {name: Taxi-JP-Reality, type: socks5, server: 127.0.0.1, port: %d, udp: false}
proxy-groups:
  - {name: PROXY, type: select, proxies: [Taxi-JP-Tsubasa, Taxi-JP-Reality, VMISS]}
  - {name: GOOGLE, type: select, proxies: [VMISS, Taxi-JP-Tsubasa, Taxi-JP-Reality]}
rules:
  - IP-CIDR,203.0.113.7/32,DIRECT,no-resolve
  - DOMAIN-SUFFIX,google.com,GOOGLE
  - DOMAIN-SUFFIX,example.cn,DIRECT
  - GEOIP,LAN,DIRECT,no-resolve
  - MATCH,PROXY
`

func newWorld(t *testing.T) *world {
	t.Helper()
	w := &world{t: t, vmiss: newExit(t, "VMISS"), jp: newExit(t, "Taxi-JP-Tsubasa"), reality: newExit(t, "Taxi-JP-Reality"), lines: make(chan string, 1024), nextPort: 20000}

	process.DefaultPackageNameResolver = func(m *C.Metadata) (string, error) {
		ownersMu.Lock()
		defer ownersMu.Unlock()
		return owners[int(m.SrcPort)], nil
	}
	// Nothing leaves this machine: DIRECT gets as far as the dial.
	dialer.DefaultSocketHook = func(network, address string, _ syscall.RawConn) error {
		host, _, _ := net.SplitHostPort(address)
		if ip, err := netip.ParseAddr(host); err == nil && !ip.IsLoopback() && !ip.IsUnspecified() {
			return errors.New("left the phone directly")
		}
		return nil
	}
	w.dns = newDNS(t)
	sub := log.Subscribe()
	go func() {
		for m := range sub {
			if strings.HasPrefix(m.Payload, "[TCP]") || strings.HasPrefix(m.Payload, "[UDP]") {
				w.lines <- m.Payload
			}
		}
	}()
	t.Cleanup(func() { log.UnSubscribe(sub) })

	return w
}

func (w *world) load(f *File) {
	w.t.Helper()
	cfg := parse(w.t, fmt.Sprintf(phoneProfile, w.dns, w.vmiss.port, w.jp.port, w.reality.port))
	Apply(cfg, f)
	parsed, err := config.ParseRawConfig(cfg)
	if err != nil {
		w.t.Fatal(err)
	}
	executor.ApplyConfig(parsed, true)
}

// line waits for the core's log line of the connection from port.
func (w *world) line(port int) string {
	w.t.Helper()
	deadline := time.After(5 * time.Second)
	for {
		select {
		case l := <-w.lines:
			if strings.Contains(l, fmt.Sprintf(":%d", port)) {
				return l
			}
		case <-deadline:
			w.t.Fatalf("no log line for port %d", port)
		}
	}
}

func (w *world) metadata(network C.NetWork, app, dst string) (*C.Metadata, int) {
	w.t.Helper()
	w.nextPort++
	port := w.nextPort
	ownersMu.Lock()
	owners[port] = app
	ownersMu.Unlock()

	m := &C.Metadata{NetWork: network, Type: C.TUN, SrcIP: netip.MustParseAddr("172.19.0.1"), SrcPort: uint16(port)}
	host, p, _ := net.SplitHostPort(dst)
	if _, err := netip.ParseAddr(host); err != nil {
		dst = net.JoinHostPort(w.fakeIP(host), p)
	}
	if err := m.SetRemoteAddress(dst); err != nil {
		w.t.Fatal(err)
	}
	return m, port
}

// fakeIP looks a name up as the phone does: at the core's DNS, getting an
// address that stands for the name.
func (w *world) fakeIP(host string) string {
	w.t.Helper()
	q := &dns.Msg{}
	q.SetQuestion(host+".", dns.TypeA)
	a, err := resolver.ServeMsg(w.t.Context(), q)
	if err != nil {
		w.t.Fatal(err)
	}
	for _, rr := range a.Answer {
		if rr, ok := rr.(*dns.A); ok {
			return rr.A.String()
		}
	}
	w.t.Fatalf("no address for %s", host)
	return ""
}

// tcp opens a connection as app and returns which exit answered and the log line.
func (w *world) tcp(app, dst string) (string, string) {
	w.t.Helper()
	m, port := w.metadata(C.TCP, app, dst)
	phone, core := net.Pipe()
	go tunnel.Tunnel.HandleTCPConn(core, m)
	_ = phone.SetDeadline(time.Now().Add(5 * time.Second))
	_, _ = phone.Write([]byte("hello"))
	answer, _ := io.ReadAll(phone)
	_ = phone.Close()
	return string(answer), w.line(port)
}

type packet struct {
	data  []byte
	reply chan string
	from  net.Addr
}

func (p *packet) Data() []byte { return p.data }
func (p *packet) WriteBack(b []byte, _ net.Addr) (int, error) {
	select {
	case p.reply <- string(b):
	default:
	}
	return len(b), nil
}
func (p *packet) Drop()               {}
func (p *packet) LocalAddr() net.Addr { return p.from }

func (w *world) udp(app, dst string) (string, string) {
	w.t.Helper()
	m, port := w.metadata(C.UDP, app, dst)
	p := &packet{data: []byte("hello"), reply: make(chan string, 1), from: &net.UDPAddr{IP: m.SrcIP.AsSlice(), Port: port}}
	tunnel.Tunnel.HandleUDPPacket(p, m)
	line := w.line(port)
	select {
	case a := <-p.reply:
		return a, line
	case <-time.After(500 * time.Millisecond):
		return "", line
	}
}

func (w *world) check(kind, app, dst, exit, rule string) {
	w.t.Helper()
	do := w.tcp
	if kind == "udp" {
		do = w.udp
	}
	answer, line := do(app, dst)
	want := exit
	if exit == "DIRECT" || exit == "REJECT" {
		want = ""
	}
	if answer != want {
		w.t.Errorf("%s %s -> %s was answered by %q, want %q\n\t%s", kind, app, dst, answer, want, line)
	}
	if !strings.Contains(line, rule) || !strings.Contains(line, exit) {
		w.t.Errorf("%s %s -> %s: want %s, %s in\n\t%s", kind, app, dst, rule, exit, line)
	}
	if app != "" && strings.HasPrefix(rule, "ProcessName") && !strings.Contains(line, app) {
		w.t.Errorf("the log does not name the app: %s", line)
	}
}

func TestInTheCore(t *testing.T) {
	w := newWorld(t)

	// Nothing set: the subscription alone decides.
	w.load(&File{})
	for _, kind := range []string{"tcp", "udp"} {
		w.check(kind, "com.a.muse", "www.example.org:443", "Taxi-JP-Tsubasa", "Match")
		w.check(kind, "com.a.muse", "www.google.com:443", "VMISS", "DomainSuffix")
		w.check(kind, "com.a.muse", "www.example.cn:443", "DIRECT", "DomainSuffix")
		w.check(kind, "com.a.muse", "203.0.113.7:554", "DIRECT", "IPCIDR")
	}

	f := &File{
		Apps: map[string]App{
			"com.a.muse":    {Target: node("VMISS")},
			"com.b.video":   {Target: node("Taxi-JP-Tsubasa")},
			"com.c.bank":    {Target: toDirect},
			"com.d.ads":     {Target: toReject},
			"com.e.tcponly": {Target: node("Taxi-JP-Reality")},
			"com.f.gone":    {Target: node("No such node")},
			"com.g.gms":     {Target: node("VMISS"), UidName: "com.g.shared"},
		},
		Sites: []Site{
			suffix("site.example.org", node("VMISS")),
			suffix("google.com", node("Taxi-JP-Tsubasa")),
			{Type: SiteDomain, Value: "only.example.net", Target: toDirect, Enabled: true},
			{Type: SiteCIDR, Value: "198.51.100.0/24", Target: node("VMISS"), Enabled: true},
			suffix("tcponly.example.net", node("Taxi-JP-Reality")),
		},
	}
	w.load(f)

	for _, kind := range []string{"tcp", "udp"} {
		// An app goes where it was sent, whatever it opens, by name or by address.
		w.check(kind, "com.a.muse", "www.example.org:443", "VMISS", "ProcessName")
		w.check(kind, "com.a.muse", "192.0.2.55:5000", "VMISS", "ProcessName")
		w.check(kind, "com.a.muse", "www.example.cn:443", "VMISS", "ProcessName")
		w.check(kind, "com.b.video", "www.youtube.com:443", "Taxi-JP-Tsubasa", "ProcessName")
		w.check(kind, "com.c.bank", "www.example.org:443", "DIRECT", "ProcessName")
		w.check(kind, "com.c.bank", "192.0.2.55:5000", "DIRECT", "ProcessName")
		w.check(kind, "com.d.ads", "www.example.org:443", "REJECT", "ProcessName")
		w.check(kind, "com.g.shared", "www.example.org:443", "VMISS", "ProcessName")

		// A site comes before an app, also before one set to go direct.
		w.check(kind, "com.b.video", "a.site.example.org:443", "VMISS", "DomainSuffix")
		w.check(kind, "com.c.bank", "a.site.example.org:443", "VMISS", "DomainSuffix")
		w.check(kind, "com.a.muse", "www.google.com:443", "Taxi-JP-Tsubasa", "DomainSuffix")
		w.check(kind, "com.a.muse", "only.example.net:443", "DIRECT", "Domain")
		w.check(kind, "com.a.muse", "not.only.example.net:443", "VMISS", "ProcessName")
		w.check(kind, "com.b.video", "198.51.100.9:443", "VMISS", "IPCIDR")

		// The company's device and the local network come before everything.
		w.check(kind, "com.a.muse", "203.0.113.7:554", "DIRECT", "IPCIDR")
		w.check(kind, "com.d.ads", "192.168.1.1:80", "DIRECT", "GeoIP")

		// Other apps follow the subscription.
		w.check(kind, "com.z.other", "www.example.org:443", "Taxi-JP-Tsubasa", "Match")
		w.check(kind, "com.z.other", "www.example.cn:443", "DIRECT", "DomainSuffix")
		w.check(kind, "", "www.example.org:443", "Taxi-JP-Tsubasa", "Match")

		// A node that is not there refuses.
		w.check(kind, "com.f.gone", "www.example.org:443", "REJECT", "ProcessName")
	}

	// A node without UDP refuses it, and does not let it out elsewhere.
	w.check("tcp", "com.e.tcponly", "www.example.org:443", "Taxi-JP-Reality", "ProcessName")
	w.check("udp", "com.e.tcponly", "www.example.org:443", "REJECT", "ProcessName")
	w.check("udp", "com.e.tcponly", "192.0.2.55:5000", "REJECT", "ProcessName")
	w.check("udp", "com.z.other", "tcponly.example.net:443", "REJECT", "DomainSuffix")

	// Changed while running, then taken back.
	f.Apps["com.a.muse"] = App{Target: node("GOOGLE")}
	w.load(f)
	w.check("tcp", "com.a.muse", "www.example.org:443", "VMISS", "ProcessName")
	delete(f.Apps, "com.a.muse")
	w.load(f)
	w.check("tcp", "com.a.muse", "www.example.org:443", "Taxi-JP-Tsubasa", "Match")

	// A node that is down fails; it is not replaced.
	f.Apps["com.a.muse"] = App{Target: node("VMISS")}
	w.vmiss.port = 1
	w.load(f)
	w.check("tcp", "com.a.muse", "www.example.org:443", "", "VMISS")
}

// The exit gets the name, not an address the phone looked up: a site sent to a
// node over TCP needs no DNS of its own.
func TestNamesAreResolvedAtTheExit(t *testing.T) {
	w := newWorld(t)
	w.load(&File{Apps: map[string]App{"com.a.muse": {Target: node("VMISS")}}, Sites: []Site{suffix("site.example.org", node("VMISS"))}})

	w.tcp("com.a.muse", "www.example.org:443")
	w.tcp("com.z.other", "a.site.example.org:443")
	want := []string{"tcp domain www.example.org:443", "tcp domain a.site.example.org:443"}
	if got := w.vmiss.seen(); fmt.Sprint(got) != fmt.Sprint(want) {
		t.Fatalf("the exit was asked for %q", got)
	}
}
