package tunnel

import (
	"context"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	N "github.com/metacubex/mihomo/common/net"
	C "github.com/metacubex/mihomo/constant"
)

// node is a stand-in for one that takes a while to connect, then answers each
// request after the round trip.
type node struct {
	C.ProxyAdapter
	dial    time.Duration
	trips   []time.Duration // for the requests, one after another
	dials   atomic.Int32
	mu      sync.Mutex
	request int
	fail    bool
}

func (n *node) DialContext(ctx context.Context, _ *C.Metadata) (C.Conn, error) {
	n.dials.Add(1)
	select {
	case <-time.After(n.dial):
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	near, far := net.Pipe()
	go func() {
		defer far.Close()
		buf := make([]byte, 4096)
		for {
			if _, err := far.Read(buf); err != nil || n.fail {
				return
			}
			n.mu.Lock()
			d := n.trips[min(n.request, len(n.trips)-1)]
			n.request++
			n.mu.Unlock()
			time.Sleep(d)
			if _, err := far.Write([]byte("HTTP/1.1 204 No Content\r\n\r\n")); err != nil {
				return
			}
		}
	}()
	return conn{N.NewExtendedConn(near)}, nil
}

type conn struct{ N.ExtendedConn }

func (conn) Chains() C.Chain               { return nil }
func (conn) ProviderChains() C.Chain       { return nil }
func (conn) AppendToChains(C.ProxyAdapter) {}
func (conn) RemoteDestination() string     { return "" }

func TestDelayIsOneRoundTrip(t *testing.T) {
	const ms = time.Millisecond
	for name, c := range map[string]struct {
		n    *node
		want time.Duration
	}{
		"slow to connect": {&node{dial: 400 * ms, trips: []time.Duration{40 * ms}}, 40 * ms},
		"first is slow":   {&node{trips: []time.Duration{300 * ms, 40 * ms}}, 40 * ms},
		"one packet late": {&node{trips: []time.Duration{40 * ms, 40 * ms, 500 * ms, 40 * ms}}, 40 * ms},
		"really that far": {&node{trips: []time.Duration{200 * ms}}, 200 * ms},
	} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			d, err := roundTrip(context.Background(), c.n, "http://test.example.org/generate_204")
			if err != nil {
				t.Fatal(err)
			}
			if d < c.want || d > c.want+30*ms {
				t.Errorf("measured %v, the round trip is %v", d, c.want)
			}
			if c.n.dials.Load() != 1 {
				t.Errorf("connected %d times", c.n.dials.Load())
			}
		})
	}
}

func TestDelayFails(t *testing.T) {
	if _, err := roundTrip(context.Background(), &node{fail: true, trips: []time.Duration{0}}, "http://test.example.org/"); err == nil {
		t.Error("a node that hangs up has a delay")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer cancel()
	if _, err := roundTrip(ctx, &node{dial: time.Hour}, "http://test.example.org/"); err == nil {
		t.Error("a node that never answers has a delay")
	}
	if _, err := roundTrip(context.Background(), &node{}, "ftp://test.example.org/"); err == nil {
		t.Error("ftp")
	}
}

func TestDelayRank(t *testing.T) {
	if !(delayRank(40) < delayRank(delayUntested) && delayRank(delayUntested) < delayRank(delayFailed)) {
		t.Error("failed nodes must come last")
	}
}
