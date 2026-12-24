package tunnel

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"net/url"
	"sort"
	"strconv"
	"sync"
	"time"

	"github.com/metacubex/mihomo/component/ca"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"

	"github.com/metacubex/http"
	"github.com/metacubex/http/httptrace"
)

const (
	delayTimeout  = 5 * time.Second
	delaySamples  = 3
	delayParallel = 4

	// delayUntested and delayFailed are what the pages get in place of a number.
	delayUntested = 0xffff
	delayFailed   = -1
	delayTesting  = -2
)

type delayRecord struct {
	delay int
	time  time.Time
}

// delays are the user's own tests, by node and test address. The core keeps
// its history to itself, and what it measures by default is not a round trip.
var delays = struct {
	sync.Mutex
	m map[string]map[string]delayRecord
}{m: map[string]map[string]delayRecord{}}

func storeDelay(name, testURL string, delay int) {
	delays.Lock()
	defer delays.Unlock()

	if delays.m[name] == nil {
		delays.m[name] = map[string]delayRecord{}
	}
	delays.m[name][testURL] = delayRecord{delay: delay, time: time.Now()}
}

// ResetDelays forgets every test, as another profile's node may have the same name.
func ResetDelays() {
	delays.Lock()
	defer delays.Unlock()

	delays.m = map[string]map[string]delayRecord{}
}

// delayOf is the newer of the user's test and the core's own check.
func delayOf(p C.Proxy, testURL string) int {
	delays.Lock()
	own, tested := delays.m[p.Name()][testURL]
	delays.Unlock()

	history := p.ExtraDelayHistories()[testURL].History
	if n := len(history); n > 0 && (!tested || history[n-1].Time.After(own.time)) {
		if history[n-1].Delay == 0 {
			return delayFailed
		}
		return int(history[n-1].Delay)
	}
	if tested {
		return own.delay
	}
	return delayUntested
}

// testURLOf is the address a group's nodes are tested with.
func testURLOf(group C.Proxy) string {
	if data, err := group.Adapter().MarshalJSON(); err == nil {
		var m struct {
			TestURL string `json:"testUrl"`
		}
		if json.Unmarshal(data, &m) == nil && m.TestURL != "" {
			return m.TestURL
		}
	}
	return C.DefaultTestURL
}

// roundTrip is the time from a request sent through the node to the first byte
// of the answer: one round trip phone, node, test site and back. The first
// request only opens the connection (dialing, the node's handshake and the
// site's TLS take several round trips) and is not counted; of the following
// ones the median is taken, so that one late packet does not decide.
func roundTrip(ctx context.Context, p C.ProxyAdapter, testURL string) (time.Duration, error) {
	u, err := url.Parse(testURL)
	if err != nil {
		return 0, err
	}
	port := u.Port()
	if port == "" {
		switch u.Scheme {
		case "https":
			port = "443"
		case "http":
			port = "80"
		default:
			return 0, errors.New("unsupported test address")
		}
	}
	dstPort, err := strconv.ParseUint(port, 10, 16)
	if err != nil {
		return 0, err
	}

	tlsConfig, err := ca.GetTLSConfig(ca.Option{})
	if err != nil {
		return 0, err
	}
	transport := &http.Transport{
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			metadata := &C.Metadata{Host: u.Hostname(), DstPort: uint16(dstPort)}
			if err := metadata.SetRemoteAddress(net.JoinHostPort(u.Hostname(), port)); err != nil {
				return nil, err
			}
			return p.DialContext(ctx, metadata)
		},
		TLSHandshakeTimeout: delayTimeout,
		TLSClientConfig:     tlsConfig,
	}
	defer transport.CloseIdleConnections()

	client := &http.Client{
		Transport: transport,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}

	var samples []time.Duration
	for i := 0; i <= delaySamples; i++ {
		var sent, answered time.Time
		trace := &httptrace.ClientTrace{
			WroteRequest:         func(httptrace.WroteRequestInfo) { sent = time.Now() },
			GotFirstResponseByte: func() { answered = time.Now() },
		}
		req, err := http.NewRequestWithContext(httptrace.WithClientTrace(ctx, trace), http.MethodHead, testURL, nil)
		if err != nil {
			return 0, err
		}
		resp, err := client.Do(req)
		if err != nil {
			if len(samples) > 0 {
				break
			}
			return 0, err
		}
		_ = resp.Body.Close()

		if i > 0 && !sent.IsZero() && answered.After(sent) {
			samples = append(samples, answered.Sub(sent))
		}
	}
	if len(samples) == 0 {
		return 0, errors.New("no answer was timed")
	}

	sort.Slice(samples, func(i, j int) bool { return samples[i] < samples[j] })

	return samples[len(samples)/2], nil
}

// testDelay tests one node and keeps the result.
func testDelay(p C.Proxy, testURL string) {
	ctx, cancel := context.WithTimeout(context.Background(), delayTimeout)
	defer cancel()

	d, err := roundTrip(ctx, p, testURL)
	if err != nil {
		log.Infoln("[DELAY] %s: failed: %s", p.Name(), err.Error())
		storeDelay(p.Name(), testURL, delayFailed)
		return
	}

	ms := int((d + time.Millisecond/2) / time.Millisecond)
	if ms < 1 {
		ms = 1
	}
	log.Infoln("[DELAY] %s: %d ms", p.Name(), ms)
	storeDelay(p.Name(), testURL, ms)
}

func testDelays(proxies []C.Proxy, testURL string) {
	wg := sync.WaitGroup{}
	limit := make(chan struct{}, delayParallel)

	for _, p := range proxies {
		switch p.Type() {
		case C.Reject, C.RejectDrop, C.Pass, C.PassRule, C.Compatible, C.Rematch, C.Dns:
			continue
		}
		wg.Add(1)
		storeDelay(p.Name(), testURL, delayTesting)
		go func(p C.Proxy) {
			defer wg.Done()

			limit <- struct{}{}
			defer func() { <-limit }()

			testDelay(p, testURL)
		}(p)
	}

	wg.Wait()
}

// TestProxy tests one node of a group.
func TestProxy(group, name string) {
	g := findGroup(group)
	if g == nil {
		return
	}
	for _, p := range g.group.Proxies() {
		if p.Name() == name {
			testURL := testURLOf(g.proxy)
			storeDelay(name, testURL, delayTesting)
			testDelay(p, testURL)
			return
		}
	}
	log.Warnln("Request delay test for `%s` in `%s`: not found", name, group)
}
