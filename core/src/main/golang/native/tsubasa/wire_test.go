package tsubasa

import (
	"bytes"
	"io"
	"net"
	"sync"
	"testing"
	"time"

	"cfa/native/tsubasa/exittest"
)

// line is the way to an exit, which looks at each datagram.
type line struct {
	addr string

	mu       sync.Mutex
	up, down seen
}

type seen struct {
	n, records, longest int
	first               [256]int // by their first byte
}

func (s *seen) note(b []byte) {
	s.n++
	s.longest = max(s.longest, len(b))
	s.first[b[0]]++
	if bytes.HasPrefix(b, []byte{0x17, 3, 3}) {
		s.records++
	}
}

// most is how many of the datagrams have the same first byte.
func (s *seen) most() (n int) {
	for _, c := range s.first {
		n = max(n, c)
	}
	return n
}

func newLine(t *testing.T, to string) *line {
	t.Helper()
	near, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { near.Close() })
	exit, _ := net.ResolveUDPAddr("udp", to)
	l := &line{addr: near.LocalAddr().String()}
	note := func(s *seen, b []byte) {
		l.mu.Lock()
		defer l.mu.Unlock()
		s.note(b)
	}
	go func() {
		far := map[string]*net.UDPConn{}
		buf := make([]byte, 65535)
		for {
			n, from, err := near.ReadFromUDP(buf)
			if err != nil {
				for _, c := range far {
					c.Close()
				}
				return
			}
			c := far[from.String()]
			if c == nil {
				if c, err = net.DialUDP("udp", nil, exit); err != nil {
					continue
				}
				far[from.String()] = c
				go func() {
					buf := make([]byte, 65535)
					for {
						n, err := c.Read(buf)
						if err != nil {
							return
						}
						note(&l.down, buf[:n])
						_, _ = near.WriteToUDP(buf[:n], from)
					}
				}()
			}
			note(&l.up, buf[:n])
			_, _ = c.Write(buf[:n])
		}
	}()

	return l
}

// What somebody on the way sees of the two kinds of node: under the obfuscation
// no datagram begins as a TLS record, or like the others, and under the QUIC
// look the phone sends none that is longer than a browser's. A profile with
// prefix = "tls" is taken at its word, for what the phone sends.
func TestOnTheWire(t *testing.T) {
	for _, tc := range []struct {
		name    string
		exit    func(testing.TB, string) *exittest.Exit
		records bool
		longest int
	}{
		{"obfs", exittest.Obfs, false, 1452},
		{"obfs with the prefix", exittest.Prefixed, true, 1452},
		{"quic", exittest.Quic, false, 1250},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Cleanup(func() { Apply(nil) })
			e := tc.exit(t, "exit")
			l, at := newLine(t, e.Addr), exittest.FreePort(t)
			spec := specOf(e, "node", at)
			spec.Server = l.addr
			Apply([]*Spec{spec})
			wantThrough(t, at, "exit")

			// Both ways as fast as it goes: the datagrams are as long as they get.
			c, err := open(at)
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			_ = c.SetDeadline(time.Now().Add(30 * time.Second))
			const size = 4 << 20
			go func() { _, _ = c.Write(make([]byte, size)) }()
			if _, err := io.CopyN(io.Discard, c, size); err != nil {
				t.Fatal(err)
			}

			l.mu.Lock()
			defer l.mu.Unlock()
			for way, s := range map[string]*seen{"from the phone": &l.up, "to the phone": &l.down} {
				t.Logf("%s: %d datagrams, %d begin as a TLS record, the longest has %d bytes, %.1f%% have the same first byte",
					way, s.n, s.records, s.longest, 100*float64(s.most())/float64(s.n))
				if s.n < 100 {
					t.Errorf("%s: only %d datagrams", way, s.n)
				}
				// (What the exit sends goes by its own setting.)
				if want := tc.records && s == &l.up; want && s.records != s.n || !want && s.records != 0 {
					t.Errorf("%s: %d of %d datagrams begin as a TLS record", way, s.records, s.n)
				}
				if tc.name == "obfs" && s.most() > s.n/10 {
					t.Errorf("%s: %d of %d datagrams have the same first byte", way, s.most(), s.n)
				}
			}
			if l.up.longest > tc.longest {
				t.Errorf("a datagram of %d bytes from the phone", l.up.longest)
			}
		})
	}
}
