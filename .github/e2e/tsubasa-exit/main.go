// tsubasa-exit is a tsubasa exit for the test on the emulator. It speaks the
// protocol for real, as tsubasa-tun -streams does, with no adapter: every
// connection asked of it it answers itself, with its name, but for port 443,
// which is passed on, as the delay test needs a site to answer. It writes a
// line for each connection.
package main

import (
	"context"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
	"strings"
	"time"

	"github.com/AFK-in-RL/tsubasa/crypto"
	"github.com/AFK-in-RL/tsubasa/relay"
	"github.com/AFK-in-RL/tsubasa/sizing"
)

func main() {
	listen := flag.String("listen", "", "UDP address")
	name := flag.String("name", "", "what it answers")
	password := flag.String("password", "", "")
	look := flag.String("look", "", "quic, or nothing for obfs")
	flag.Parse()

	addr, err := net.ResolveUDPAddr("udp", *listen)
	if err != nil {
		log.Fatal(err)
	}
	conn, err := net.ListenUDP("udp", addr)
	if err != nil {
		log.Fatal(err)
	}
	// Where packets that are no streams would go: nowhere.
	sink, err := net.ListenUDP("udp", net.UDPAddrFromAddrPort(netip.MustParseAddrPort("127.0.0.1:0")))
	if err != nil {
		log.Fatal(err)
	}

	cfg := relay.Config{
		PSK: crypto.DerivePSK(*password), Win: sizing.Window{}, MaxWire: 1452, Policy: sizing.Auto, Streams: true,
		FEC:  relay.FECConfig{Enabled: true},
		Look: *look,
		Dial: func(ctx context.Context, network, addr string) (net.Conn, error) {
			fmt.Println("dial", network, addr)
			if _, port, _ := net.SplitHostPort(addr); port == "443" {
				return (&net.Dialer{Timeout: 10 * time.Second}).DialContext(ctx, network, addr)
			}
			near, far := net.Pipe()
			go answer(far, network, *name, strings.HasSuffix(addr, ":90"))
			return near, nil
		},
	}
	if *look == "" {
		cfg.Obfs = true
	}
	fmt.Println("listening on", conn.LocalAddr())
	log.Fatal(relay.NewServer(conn, sink.LocalAddr().(*net.UDPAddr), cfg).Run(context.Background()))
}

// answer says name to who has said something: upload has it wait for a whole megabyte.
func answer(c net.Conn, network, name string, upload bool) {
	defer c.Close()
	if _, err := c.Read(make([]byte, 65535)); err != nil {
		return
	}
	if upload {
		if _, err := io.CopyN(io.Discard, c, 1<<20-65535); err != nil {
			return
		}
	}
	if network == "tcp" {
		fmt.Fprint(c, "HTTP/1.0 200 OK\r\n\r\n")
	}
	fmt.Fprintf(c, "EXIT=%s\n", name)
	if network != "tcp" {
		time.Sleep(3 * time.Second)
	}
}
