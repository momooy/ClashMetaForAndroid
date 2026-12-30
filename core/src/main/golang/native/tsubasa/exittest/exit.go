// Package exittest is a tsubasa exit for tests: it speaks the protocol for
// real, and in place of going out to the internet it answers every connection
// asked of it itself, with its own name.
package exittest

import (
	"context"
	"fmt"
	"net"
	"sync/atomic"
	"testing"

	"github.com/AFK-in-RL/tsubasa/crypto"
	"github.com/AFK-in-RL/tsubasa/relay"
	"github.com/AFK-in-RL/tsubasa/sizing"
)

// Exit is one exit.
type Exit struct {
	Name, Password string
	Addr           string // UDP
	// Config is what a node needs beside the address and the password.
	Config string
	// Taken counts the connections it was asked for.
	Taken atomic.Int32
}

// Obfs is an exit in the shape of the 15300 one, and Quic in that of the 443
// one.
func Obfs(t testing.TB, name string) *Exit {
	return start(t, &Exit{Name: name, Config: "[fec]\nenabled = true\n[obfs]\nenabled = true\n"}, func(c *relay.Config) {
		c.Obfs = true
	})
}

// Prefixed is Obfs with a profile from before 313, which has each packet begin
// as a TLS record does.
func Prefixed(t testing.TB, name string) *Exit {
	e := Obfs(t, name)
	e.Config += "prefix = \"tls\"\n"

	return e
}

func Quic(t testing.TB, name string) *Exit {
	return start(t, &Exit{Name: name, Config: "tun-addr = \"10.43.0.2/24\"\ntransport = \"udp\"\nlook = \"quic\"\nlook-name = \"example.com\"\n[fec]\nenabled = true\n"}, func(c *relay.Config) {
		c.Look = "quic"
	})
}

func start(t testing.TB, e *Exit, shape func(*relay.Config)) *Exit {
	t.Helper()
	e.Password = "password-of-" + e.Name

	conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	sink, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	e.Addr = conn.LocalAddr().String()

	cfg := relay.Config{
		PSK: crypto.DerivePSK(e.Password), Win: sizing.Window{}, MaxWire: 1452, Policy: sizing.Auto, Streams: true,
		FEC: relay.FECConfig{Enabled: true},
		Dial: func(context.Context, string, string) (net.Conn, error) {
			e.Taken.Add(1)
			near, far := net.Pipe()
			go func() {
				defer far.Close()
				buf := make([]byte, 4096)
				for {
					n, err := far.Read(buf)
					if err != nil {
						return
					}
					if _, err := fmt.Fprintf(far, "%s:%s", e.Name, buf[:n]); err != nil {
						return
					}
				}
			}()

			return near, nil
		},
	}
	shape(&cfg)

	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	t.Cleanup(func() { cancel(); conn.Close(); <-done; sink.Close() })
	srv := relay.NewServer(conn, sink.LocalAddr().(*net.UDPAddr), cfg)
	go func() { _ = srv.Run(ctx); close(done) }()

	return e
}

// FreePort is a loopback port nothing listens on just now.
func FreePort(t testing.TB) string {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()

	return l.Addr().String()
}
