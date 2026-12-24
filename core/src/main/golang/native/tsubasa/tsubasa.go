// Package tsubasa runs yamabiko's proxy mode inside the core, so that a
// profile can send what its rules choose over the tsubasa protocol.
//
// A profile turns it on with a top-level block:
//
//	tsubasa:
//	  server: vps.example.com:15300   # the tsubasa-tun exit (tsubasa-tun -streams)
//	  password: "the tunnel's password"
//	  # name: tsubasa                 # the proxy the block adds (default tsubasa)
//	  # listen: 127.0.0.1:7899        # where the local proxy listens
//	  # config: |                     # more yamabiko settings, as TOML
//	  #   transport = "auto"
//
// or, for several nodes, with a list of such blocks, tsubasa-nodes, each with
// a name and a listen of its own (nodes.go). A profile has one or the other.
//
// A block adds a socks5 proxy of its name, pointing at its local proxy, to the
// profile's proxies; the profile's groups and rules use it like any other.
// yamabiko's sockets to the exit are given to VpnService.protect, so they do
// not loop into the VPN (run.go).
//
// yamabiko and tsubasa are under the PolyForm Noncommercial License: a build
// with this package is for noncommercial use only.
package tsubasa

import (
	"errors"
	"fmt"
	"net"
	"regexp"
	"strconv"
	"strings"
)

// DefaultName is the name of the proxy a block adds when it names none.
const DefaultName = "tsubasa"

// DefaultListen is where the local proxy listens when the block says nothing.
const DefaultListen = "127.0.0.1:7899"

// Spec is a profile's tsubasa block.
type Spec struct {
	Name     string `yaml:"name"`
	Server   string `yaml:"server"`
	Password string `yaml:"password"`
	Listen   string `yaml:"listen"`
	Config   string `yaml:"config"`
}

var (
	reListen = regexp.MustCompile(`(?m)^\s*socks-listen\s*=`)
	reExits  = regexp.MustCompile(`(?m)^\s*(exits|nodes|server)\s*=`)
	rePass   = regexp.MustCompile(`(?m)^\s*password\s*=`)
	reTable  = regexp.MustCompile(`(?m)^\s*\[`)
)

// ProxyName is the name of the proxy the block adds.
func (s *Spec) ProxyName() string {
	if n := strings.TrimSpace(s.Name); n != "" {
		return n
	}
	return DefaultName
}

// ListenAddr is where the local proxy listens: always on the loopback.
func (s *Spec) ListenAddr() (host string, port int, err error) {
	if host, port, err = s.listenAddr(); err != nil {
		err = fmt.Errorf("tsubasa.%w", err)
	}
	return host, port, err
}

func (s *Spec) listenAddr() (host string, port int, err error) {
	l := strings.TrimSpace(s.Listen)
	if l == "" {
		l = DefaultListen
	}
	h, p, err := net.SplitHostPort(l)
	if err != nil {
		return "", 0, fmt.Errorf("listen %q: %v", l, err)
	}
	if ip := net.ParseIP(h); ip == nil || !ip.IsLoopback() {
		return "", 0, fmt.Errorf("listen %q: must be a loopback address, such as %s", l, DefaultListen)
	}
	n, err := strconv.Atoi(p)
	if err != nil || n <= 0 || n > 65535 {
		return "", 0, fmt.Errorf("listen %q: bad port", l)
	}
	return h, n, nil
}

var reQuoted = regexp.MustCompile(`"([^"]*)"|'([^']*)'`)

// Secrets are the block's values that must not go out with a log: the exit's
// address, with and without its port, and the password.
func (s *Spec) Secrets() []string {
	out := s.passwords()
	add := func(server string) {
		if server = strings.TrimSpace(server); server == "" {
			return
		}
		out = append(out, server)
		if host, _, err := net.SplitHostPort(server); err == nil {
			out = append(out, host)
		}
	}
	add(s.Server)

	for _, line := range strings.Split(s.Config, "\n") {
		if !reExits.MatchString(line) {
			continue
		}
		for _, m := range reQuoted.FindAllStringSubmatch(line, -1) {
			v := m[1] + m[2]
			if i := strings.IndexByte(v, '='); i >= 0 {
				v = v[i+1:]
			}
			add(v)
		}
	}

	return out
}

// passwords are those of the block, of its own field and of its settings.
func (s *Spec) passwords() []string {
	out := []string{s.Password}
	for _, line := range strings.Split(s.Config, "\n") {
		if rePass.MatchString(line) {
			for _, m := range reQuoted.FindAllStringSubmatch(line, -1) {
				out = append(out, m[1]+m[2])
			}
		}
	}

	return out
}

// TOML is the yamabiko configuration the block describes.
func (s *Spec) TOML() (string, error) {
	host, port, err := s.ListenAddr()
	if err != nil {
		return "", err
	}
	extra := strings.TrimSpace(s.Config)
	if reListen.MatchString(extra) {
		return "", errors.New("tsubasa.config sets socks-listen: use tsubasa.listen instead")
	}
	server := strings.TrimSpace(s.Server)
	if server == "" && !reExits.MatchString(extra) {
		return "", errors.New("tsubasa: no server is given")
	}
	if server != "" && reExits.MatchString(extra) {
		return "", errors.New("tsubasa: server is given twice, in tsubasa.server and in tsubasa.config")
	}
	if s.Password == "" && !rePass.MatchString(extra) {
		return "", errors.New("tsubasa: no password is given")
	}
	// Top-level keys go before the first table of the extra settings.
	head, tail := extra, ""
	if loc := reTable.FindStringIndex(extra); loc != nil {
		head, tail = extra[:loc[0]], extra[loc[0]:]
	}
	var b strings.Builder
	if s.Password != "" {
		fmt.Fprintf(&b, "password = %s\n", quote(s.Password))
	}
	if server != "" {
		fmt.Fprintf(&b, "exits = [%s]\n", quote("vps="+server))
	}
	fmt.Fprintf(&b, "socks-listen = %s\n", quote(net.JoinHostPort(host, strconv.Itoa(port))))
	if head = strings.TrimSpace(head); head != "" {
		b.WriteString(head + "\n")
	}
	if tail != "" {
		b.WriteString(tail + "\n")
	}
	return b.String(), nil
}

// Proxy is the socks5 proxy the block adds to the profile.
func (s *Spec) Proxy() (map[string]any, error) {
	host, port, err := s.ListenAddr()
	if err != nil {
		return nil, err
	}
	return map[string]any{
		"name":   s.ProxyName(),
		"type":   "socks5",
		"server": host,
		"port":   port,
		"udp":    true,
	}, nil
}

// quote is a TOML basic string.
func quote(v string) string {
	var b strings.Builder
	b.WriteByte('"')
	for _, r := range v {
		switch {
		case r == '"' || r == '\\':
			b.WriteByte('\\')
			b.WriteRune(r)
		case r < 0x20 || r == 0x7f:
			fmt.Fprintf(&b, "\\u%04X", r)
		default:
			b.WriteRune(r)
		}
	}
	b.WriteByte('"')
	return b.String()
}
