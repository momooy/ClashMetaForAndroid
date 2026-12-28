package tsubasa

import (
	"context"
	stdlog "log"
	"maps"
	"net"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/AFK-in-RL/yamabiko/mobile"

	"cfa/native/app"

	"github.com/metacubex/mihomo/log"
)

// A node's local proxy listens from the time the profile is loaded, and its
// tunnel is there only while something goes through it: the first connection
// makes it, and it is closed idleSeconds after the last one ended. Of several
// nodes only those in use cost the battery anything. A tunnel that is up opens
// a socket every second to see which network it leaves by, and asks its exit
// every keepalive, whether or not anything goes through it; and with error
// correction it looks every 25 ms for something to send. With the screen off it
// does none of that (SetResting).
const idleSeconds = 60

// protector gives a socket to VpnService.protect, through the same hook the
// core's own sockets use. A socket the VPN does not take fails its connection:
// it would come back in by the VPN.
type protector struct{}

func (protector) Protect(fd int) bool { return app.MarkSocket(fd) }

// How long a node that could not listen, or ended by itself, waits before it
// is started again. Variables for the tests.
var (
	retryFirst = 2 * time.Second
	retryMost  = time.Minute
)

// running are the nodes, by name. Each is a goroutine of its own, with its own
// proxy, retries and end; they share nothing, so that what one runs into stays
// with it. What changes them (Apply, Restart) holds the lock, and never waits
// for a tunnel or for a node to end.
var running struct {
	sync.Mutex
	nodes map[string]*node
	// resting is what SetResting last said, for those that start later.
	resting bool
	// ports are, by the address listened on, the node that last had it: one
	// that takes an address over waits for the one before to have let go.
	ports map[string]*node
}

// node is one node, from Apply to the change that ends it. A change is another
// node, never this one again, so nothing late of this one reaches its successor.
type node struct {
	spec   *Spec
	config string // TOML
	listen string
	ctx    context.Context
	stop   context.CancelFunc
	done   chan struct{}
	proxy  *mobile.Proxy
}

// Apply runs the nodes specs describe and no others. One that is described as
// it runs already goes on undisturbed; one that changed is started again.
func Apply(specs []*Spec) {
	running.Lock()
	defer running.Unlock()

	want := map[string]*Spec{}
	for _, spec := range specs {
		config, err := spec.TOML()
		if err != nil { // only of the single block: a list is checked before
			log.Errorln("[TSUBASA] %s: %s", spec.ProxyName(), spec.withoutPasswords(err.Error()))

			continue
		}
		want[spec.ProxyName()] = spec
		if n := running.nodes[spec.ProxyName()]; n != nil && n.config != config {
			end(n)
		}
	}
	for name, n := range running.nodes {
		if want[name] == nil {
			end(n)
		}
	}
	for name, spec := range want {
		if running.nodes[name] == nil {
			start(spec)
		}
	}
}

// Restart starts the nodes again, so that their sockets are opened anew: what
// the VPN protects changes when the VPN starts.
func Restart() {
	running.Lock()
	defer running.Unlock()

	// Not over the map itself: one put back while it is gone through can come
	// up again.
	for _, n := range slices.Collect(maps.Values(running.nodes)) {
		end(n)
		start(n.spec)
	}
}

// SetResting says that the phone's screen is off, or on again. A tunnel at rest
// stays up and carries what comes; but with nothing to carry it asks its exit
// every 50 seconds or so, and does nothing else by the clock.
func SetResting(on bool) {
	running.Lock()
	defer running.Unlock()

	running.resting = on
	for _, n := range running.nodes {
		n.proxy.SetResting(on)
	}
}

// Check has every tunnel that is up see at once whether it still carries, and
// be made again if not: for when the screen comes on, and when the system says
// that the network is another. It does not wait for them, and costs a question
// each when all is well.
func Check() {
	running.Lock()
	defer running.Unlock()

	for _, n := range running.nodes {
		n.proxy.Check()
	}
}

// end has a node stop, and forgets it. The lock is held.
func end(n *node) {
	n.stop()
	delete(running.nodes, n.spec.ProxyName())
}

// start runs a node for spec, whose TOML is known to be good. The lock is held.
func start(spec *Spec) {
	config, _ := spec.TOML()
	host, port, _ := spec.ListenAddr()
	listen := net.JoinHostPort(host, strconv.Itoa(port))

	n := &node{spec: spec, config: config, listen: listen, done: make(chan struct{})}
	n.ctx, n.stop = context.WithCancel(context.Background())
	n.proxy, _ = mobile.NewProxy(n)
	n.proxy.SetResting(running.resting)

	if running.nodes == nil {
		running.nodes, running.ports = map[string]*node{}, map[string]*node{}
	}
	before := running.ports[listen]
	running.nodes[spec.ProxyName()], running.ports[listen] = n, n

	go n.run(before)
}

// Log implements mobile.Logger.
func (n *node) Log(line string) { n.infoln(line) }

func (n *node) infoln(line string) {
	log.Infoln("[TSUBASA] %s: %s", n.spec.ProxyName(), n.spec.withoutPasswords(strings.TrimPrefix(line, "yamabiko: ")))
}

func (n *node) errorln(line string) {
	log.Errorln("[TSUBASA] %s: %s", n.spec.ProxyName(), n.spec.withoutPasswords(line))
}

func (n *node) run(before *node) {
	defer close(n.done)
	defer func() {
		running.Lock()
		if running.ports[n.listen] == n {
			delete(running.ports, n.listen)
		}
		running.Unlock()
	}()

	if before != nil {
		<-before.done // it is ended, or this one would not have its address
	}
	unhook := context.AfterFunc(n.ctx, n.proxy.Stop)
	defer unhook()

	retry := retryFirst
	for n.ctx.Err() == nil {
		began := time.Now()
		if err := n.proxy.StartOnDemand(n.config, protector{}, idleSeconds); err != nil {
			if n.ctx.Err() == nil {
				n.errorln("does not start: " + n.spec.withoutValues(err.Error()) + "; tried again in " + retry.String())
			}
		} else {
			if n.ctx.Err() != nil { // stopped before there was anything to stop
				n.proxy.Stop()
			}
			n.proxy.Wait()
			if n.ctx.Err() == nil {
				n.errorln("ended: " + n.spec.withoutValues(n.proxy.LastError()) + "; started again in " + retry.String())
			}
			if time.Since(began) > retryMost {
				retry = retryFirst
			}
		}
		select {
		case <-n.ctx.Done():
		case <-time.After(retry):
			retry = min(retry*2, retryMost)
		}
	}
	n.infoln("stopped")
}

// stray takes what is written to the standard logger. mobile turns that to a
// buffer of its own, which nobody reads here; a node's own lines come by Log.
type stray struct{}

func (stray) Write(p []byte) (int, error) {
	log.Infoln("%s", strings.TrimRight(string(p), "\n"))

	return len(p), nil
}

func init() {
	stdlog.SetOutput(stray{})
	stdlog.SetFlags(0)
}
