// Package tailnet knows which of the profile's tailscale nodes wait for their
// user to log in, and where. The core only writes the link to its log, once,
// where nobody may be looking; the app shows it from here.
package tailnet

import (
	"context"
	"encoding/json"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"sync"
	"time"
	"unsafe"

	"github.com/metacubex/mihomo/adapter/outbound"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"

	"github.com/metacubex/tailscale/ipn"
	"github.com/metacubex/tailscale/tsnet"
)

// askAfter is how long a link may take to come by itself.
const askAfter = 5 * time.Second

// Login is a node that waits to be let into its user's tailnet.
type Login struct {
	Name string `json:"name"`
	URL  string `json:"url"`
}

// node is a tailscale node of the profile that runs. It holds nothing that keeps
// the core from closing the node when the profile is loaded again.
type node struct {
	name    string
	out     *outbound.Tailscale
	watched bool
	url     string
}

var current struct {
	sync.Mutex
	nodes   []*node
	changed chan struct{} // closed at the next change
}

func init() {
	current.changed = make(chan struct{})
	go listen()
}

// Apply takes over the nodes of the profile that was loaded. One that has never
// been logged in to is started at once: the core would do that with the first
// connection to it, which can only fail.
func Apply(proxies map[string]C.Proxy) {
	var nodes []*node
	for name, p := range proxies {
		if p.Type() != C.Tailscale {
			continue
		}
		if t := inner(p); t != nil {
			nodes = append(nodes, &node{name: name, out: t})
		}
	}
	slices.SortFunc(nodes, func(a, b *node) int { return strings.Compare(a.name, b.name) })

	current.Lock()
	current.nodes = nodes
	tell()
	current.Unlock()

	for _, n := range nodes {
		if !loggedIn(n.out) {
			go start(n.out)
		}
	}
}

// Logins are the nodes that wait for a login now.
func Logins() []Login {
	current.Lock()
	defer current.Unlock()

	return logins()
}

// Waits says whether the node called name waits for a login.
func Waits(name string) bool {
	return slices.ContainsFunc(Logins(), func(l Login) bool { return l.Name == name })
}

// Watch calls f with Logins, and again after each change, until f returns false.
func Watch(f func([]Login) bool) {
	var last []Login
	for first := true; ; first = false {
		current.Lock()
		now, changed := logins(), current.changed
		current.Unlock()

		if first || !slices.Equal(now, last) {
			if last = now; !f(now) {
				return
			}
		}
		<-changed
	}
}

func logins() []Login {
	list := []Login{}
	for _, n := range current.nodes {
		if n.url != "" {
			list = append(list, Login{Name: n.name, URL: n.url})
		}
	}

	return list
}

// tell wakes Watch. The lock is held.
func tell() {
	close(current.changed)
	current.changed = make(chan struct{})
}

// listen finds out when a node has been started, by the first line it writes to
// the log. Asking the node itself would start it.
func listen() {
	sub := log.Subscribe()
	defer log.UnSubscribe(sub)

	for msg := range sub {
		rest, ok := strings.CutPrefix(msg.Payload, "[Tailscale](")
		if !ok {
			continue
		}
		current.Lock()
		for _, n := range current.nodes {
			if !n.watched && strings.HasPrefix(rest, n.name+")") {
				n.watched = true
				go n.watch()
			}
		}
		current.Unlock()
	}
}

// watch follows a node that runs, until the core closes it.
func (n *node) watch() {
	server := serverOf(n.out)
	if server == nil {
		return
	}
	defer n.set("")

	client, err := server.LocalClient()
	if err != nil {
		return
	}
	bus, err := client.WatchIPNBus(context.Background(), ipn.NotifyInitialState)
	if err != nil {
		return
	}
	defer bus.Close()

	// The core asks for a link only as the node starts. A login that ends later, as
	// it does after half a year, has none until it is asked for.
	ask := time.AfterFunc(time.Hour, func() {
		if n.link() == "" {
			_ = client.StartLoginInteractive(context.Background())
		}
	})
	ask.Stop()
	defer ask.Stop()

	for {
		event, err := bus.Next()
		if err != nil {
			return
		}
		if event.BrowseToURL != nil {
			n.set(*event.BrowseToURL)
		}
		switch {
		case event.LoginFinished != nil:
			n.set("")
		case event.State == nil || *event.State == ipn.NoState:
		case *event.State == ipn.NeedsLogin:
			ask.Reset(askAfter)
		default:
			ask.Stop()
			n.set("")
		}
	}
}

func (n *node) link() string {
	current.Lock()
	defer current.Unlock()

	return n.url
}

func (n *node) set(link string) {
	if u, err := url.Parse(link); err != nil || u.Host == "" || u.Scheme != "https" && u.Scheme != "http" {
		link = "" // what a browser is not to be sent to
	}

	current.Lock()
	defer current.Unlock()

	if n.url != link {
		n.url = link
		tell()
	}
}

// start has the core start the node. It fails without a login, which is no matter.
func start(t *outbound.Tailscale) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	c, err := t.DialContext(ctx, &C.Metadata{
		NetWork: C.TCP,
		DstIP:   netip.AddrFrom4([4]byte{100, 100, 100, 100}), // the tailnet's own service
		DstPort: 80,
	})
	if err == nil {
		_ = c.Close()
	}
}

// loggedIn says whether the node has a login on this phone, or a key to make one.
func loggedIn(t *outbound.Tailscale) bool {
	server := serverOf(t)
	if server == nil || server.AuthKey != "" {
		return true // or nothing to be known of it: then it is left alone
	}
	data, err := os.ReadFile(filepath.Join(server.Dir, "tailscaled.state"))
	if err != nil {
		return !os.IsNotExist(err)
	}
	var state map[string][]byte
	if json.Unmarshal(data, &state) != nil {
		return true
	}
	var profiles map[string]any
	if json.Unmarshal(state[string(ipn.KnownProfilesStateKey)], &profiles) != nil {
		return false
	}

	return len(profiles) > 0
}

// inner takes the wrappers off. They are what the core keeps, and it closes the
// node when it has dropped the last of them.
func inner(p C.ProxyAdapter) *outbound.Tailscale {
	for range 5 {
		if t, ok := p.(*outbound.Tailscale); ok {
			return t
		}
		v := reflect.Indirect(reflect.ValueOf(p))
		if v.Kind() != reflect.Struct {
			return nil
		}
		f := v.FieldByName("ProxyAdapter")
		if !f.IsValid() || !f.CanInterface() {
			return nil
		}
		next, ok := f.Interface().(C.ProxyAdapter)
		if !ok {
			return nil
		}
		p = next
	}

	return nil
}

// serverOf reads a field the core keeps to itself. A core that calls it otherwise
// makes the test fail, and here leaves the login to the log as before.
func serverOf(t *outbound.Tailscale) *tsnet.Server {
	f := reflect.ValueOf(t).Elem().FieldByName("server")
	if !f.IsValid() || f.Type() != reflect.TypeFor[*tsnet.Server]() {
		return nil
	}

	return *(**tsnet.Server)(unsafe.Pointer(f.UnsafeAddr()))
}
