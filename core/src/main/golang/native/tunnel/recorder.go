package tunnel

import (
	"net/netip"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"cfa/native/tailnet"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/component/process"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

// The core forgets a connection the moment it is closed, and never lists one
// that did not come about. The recorder keeps both for the connections page,
// and adds up what each app sent through each node.
//
// It needs no change to the core: the core's log says when there is something
// new, and the counters of a connection can still be read after its end.

const (
	// historyLimit is how many ended connections are kept, in memory only.
	historyLimit = 500
	// inboxLimit is only reached when nobody has looked for long.
	inboxLimit = 2000
	// recordEvery is how often open connections are looked at.
	recordEvery = 2 * time.Second
	// recordAtRest is the same with the screen off: what is counted is the same,
	// and only the end of a connection is noted this much late.
	recordAtRest = 30 * time.Second
	// retryWithin is longer than the core goes on dialing for one connection.
	retryWithin = 15 * time.Second

	// CoreApp stands for connections of the core itself, such as updates.
	CoreApp = "#core"
)

// Usage is what app sent and received through node since it was last asked for.
type Usage struct {
	Node     string `json:"node"`
	App      string `json:"app"` // empty when Android could not tell
	Upload   int64  `json:"upload"`
	Download int64  `json:"download"`
}

type usageKey struct{ node, app string }

// record is a connection being watched. Its counters are the core's own.
type record struct {
	info     *statistic.TrackerInfo
	app      string
	up, down int64       // added to the usage already
	round    uint64      // the last look that found it open
	ended    *Connection // set once it is gone, for one more look at the counters
	hidden   bool        // not for the connections page
	source   string
}

// attempt is a connection the core has not brought about so far.
type attempt struct {
	entry *Connection
	last  time.Time
}

// news is what a line of the log said.
type news struct {
	at      time.Time
	source  string      // set when the connection has come about
	attempt string      // which connection it is about
	ended   *Connection // nil when the connection has simply come about
	failed  bool        // the core may try again
}

type recorder struct {
	// Never held while something is logged: the core's log waits for its
	// readers, and one of them is here.
	inboxMu sync.Mutex
	inbox   []news

	wake   chan struct{} // there is something to look at now
	atRest atomic.Bool

	mu       sync.Mutex
	round    uint64
	open     map[*statistic.TrackerInfo]*record
	usage    map[usageKey]*Usage
	ended    []*Connection // the newest last
	attempts map[string]*attempt
	listed   map[string]*record // the last connection from each source
	expected map[string]bool    // logged, but not seen in the core's list yet
	lastID   uint64
}

func newRecorder() *recorder {
	return &recorder{
		wake:     make(chan struct{}, 1),
		open:     map[*statistic.TrackerInfo]*record{},
		usage:    map[usageKey]*Usage{},
		attempts: map[string]*attempt{},
		listed:   map[string]*record{},
		expected: map[string]bool{},
	}
}

var recorded = newRecorder()

func init() {
	go recorded.run()
}

func (r *recorder) rest(on bool) {
	if r.atRest.Swap(on) && !on {
		r.stir()
	}
}

func (r *recorder) stir() {
	select {
	case r.wake <- struct{}{}:
	default:
	}
}

func (r *recorder) every() time.Duration {
	if r.atRest.Load() {
		return recordAtRest
	}

	return recordEvery
}

func (r *recorder) run() {
	wake := r.wake

	go func() {
		for event := range log.Subscribe() {
			if item, ok := read(event.Payload); ok {
				r.inboxMu.Lock()
				if len(r.inbox) < inboxLimit {
					r.inbox = append(r.inbox, item)
				}
				r.inboxMu.Unlock()
				r.stir()
			}
		}
	}()

	// While nothing is open there is nothing to do until the log says so.
	for idle := 0; ; idle++ {
		if idle < 2 {
			select {
			case <-wake:
			case <-time.After(r.every()):
			}
		} else {
			<-wake
		}

		// The core lists a connection right after it has logged it. Some are over
		// after a few milliseconds, so there is no waiting for the next round.
		for pause := 300 * time.Microsecond; r.lookNow(); pause *= 2 {
			if pause > 10*time.Millisecond {
				r.giveUp()
				break
			}
			select {
			case <-wake:
				pause = 300 * time.Microsecond
			case <-time.After(pause):
			}
		}

		if r.busy() {
			idle = -1
		}
	}
}

// lookNow says whether a connection that was logged is still to be listed.
func (r *recorder) lookNow() bool {
	r.mu.Lock()
	defer r.mu.Unlock()

	r.look()

	return len(r.expected) > 0
}

func (r *recorder) giveUp() {
	r.mu.Lock()
	defer r.mu.Unlock()

	clear(r.expected)
}

func (r *recorder) busy() bool {
	r.mu.Lock()
	defer r.mu.Unlock()

	return len(r.open) > 0 || len(r.attempts) > 0
}

// look compares the open connections with those of the last time.
func (r *recorder) look() {
	r.takeIn()

	r.round++
	now := time.Now()

	statistic.DefaultManager.Range(func(c statistic.Tracker) bool {
		info := c.Info()
		if info == nil || info.Metadata == nil {
			return true
		}
		known := r.open[info]
		if known == nil {
			known = newRecord(info)
			r.open[info] = known
			known.source = sourceOf(info.Metadata)
			r.listed[known.source] = known
			delete(r.expected, known.source)
		}
		known.round = r.round
		return true
	})

	for info, known := range r.open {
		r.count(known)

		switch {
		case known.round == r.round:
		case known.ended == nil:
			// The core may still be adding the last of it.
			known.ended = describeConnection(info, known.app)
			known.ended.End = milliseconds(now)
			if !known.hidden {
				r.keep(known.ended)
			}
		default:
			known.ended.Upload, known.ended.Download = info.UploadTotal.Load(), info.DownloadTotal.Load()
			delete(r.open, info)
			if r.listed[known.source] == known {
				delete(r.listed, known.source)
			}
		}
	}

	for key, a := range r.attempts {
		if now.Sub(a.last) > retryWithin {
			delete(r.attempts, key)
		}
	}
}

func newRecord(info *statistic.TrackerInfo) *record {
	if info.Metadata.Type == C.INNER {
		return &record{info: info, app: CoreApp, hidden: true}
	}

	// The core looks for the app only when a rule asks. For the others it is
	// looked up here, while the connection is open and Android can still tell.
	app := info.Metadata.Process
	if app == "" {
		app, _ = process.FindPackageName(info.Metadata)
	}

	// What a rule rejects is over at once: the log has it.
	return &record{info: info, app: app, hidden: rejects(exitOf(info.Chain))}
}

func (r *recorder) count(known *record) {
	up, down := known.info.UploadTotal.Load(), known.info.DownloadTotal.Load()
	moreUp, moreDown := up-known.up, down-known.down
	if moreUp == 0 && moreDown == 0 {
		return
	}
	known.up, known.down = up, down

	node := exitOf(known.info.Chain)
	if rejects(node) {
		return
	}
	key := usageKey{node, known.app}
	sum := r.usage[key]
	if sum == nil {
		sum = &Usage{Node: node, App: known.app}
		r.usage[key] = sum
	}
	sum.Upload += moreUp
	sum.Download += moreDown
}

func (r *recorder) keep(c *Connection) {
	r.ended = append(r.ended, c)
	if over := len(r.ended) - historyLimit; over > 0 {
		r.ended = append([]*Connection{}, r.ended[over:]...)
	}
}

func (r *recorder) forget(c *Connection) {
	for i := len(r.ended) - 1; i >= 0; i-- {
		if r.ended[i] == c {
			r.ended = append(r.ended[:i:i], r.ended[i+1:]...)
			return
		}
	}
}

// moveUp makes c the newest.
func (r *recorder) moveUp(c *Connection) {
	r.forget(c)
	r.keep(c)
}

// The lines of the core's log on connections (logMetadata and logMetadataErr in
// its tunnel.go). recorder_test.go has the core write them.
var (
	openedLine = regexp.MustCompile(`^\[(TCP|UDP)\] (\S+?)(?:\(([^()\s]*)\))? --> (\S+) (?:match ([\w-]+)(?:\((.*)\))? |doesn't match any rule )?using (.+)$`)
	failedLine = regexp.MustCompile(`(?s)^\[(TCP|UDP)\] dial (.+?) (?:\(match ([\w-]+)/(.*)\) )?(\S+?)(?:\(([^()\s]*)\))? --> (\S+) error: (.*)$`)
)

// read makes out a line of the core's log; most are not about connections.
func read(line string) (news, bool) {
	if !strings.HasPrefix(line, "[TCP]") && !strings.HasPrefix(line, "[UDP]") {
		return news{}, false
	}
	now := time.Now()

	if m := openedLine.FindStringSubmatch(line); m != nil {
		item := news{at: now, source: m[1] + " " + m[2], attempt: m[1] + " " + m[2] + " " + m[4]}
		if exit, via := splitChain(m[7]); rejects(exit) && m[2] != C.MihomoName {
			item.ended = newEnded(m[1], m[3], m[4], m[5], m[6], now)
			item.ended.Exit, item.ended.Via = exit, via
		}
		return item, true
	}

	if m := failedLine.FindStringSubmatch(line); m != nil && m[5] != C.MihomoName {
		item := news{at: now, attempt: m[1] + " " + m[5] + " " + m[7], failed: true}
		item.ended = newEnded(m[1], m[6], m[7], m[3], m[4], now)
		item.ended.Exit = m[2]
		item.ended.Error = m[8]
		if tailnet.Waits(m[2]) {
			item.ended.Error = "tailscale needs a login: " + m[8]
		}
		if len(item.ended.Error) > 500 {
			item.ended.Error = strings.ToValidUTF8(item.ended.Error[:500], "")
		}
		return item, true
	}

	return news{}, false
}

// takeIn works through what the log said since the last look.
func (r *recorder) takeIn() {
	r.inboxMu.Lock()
	inbox := r.inbox
	r.inbox = nil
	r.inboxMu.Unlock()

	for _, item := range inbox {
		earlier := r.attempts[item.attempt]

		switch {
		case item.failed && earlier != nil:
			// The core tries one connection several times.
			earlier.entry.Error, earlier.entry.End, earlier.last = item.ended.Error, item.ended.End, item.at
			r.moveUp(earlier.entry)
		case item.failed:
			// The log names what the rule named, which can be a group.
			item.ended.Exit, item.ended.Via = selected(item.ended.Exit)
			r.attempts[item.attempt] = &attempt{entry: r.merge(item.ended), last: item.at}
		default:
			if earlier != nil {
				// It came about after all.
				delete(r.attempts, item.attempt)
				if earlier.entry.Count--; earlier.entry.Count <= 0 {
					r.forget(earlier.entry)
				}
			}
			if item.ended != nil {
				r.merge(item.ended)
			} else if known := r.listed[item.source]; known == nil || known.info.Start.Before(item.at.Add(-time.Second)) {
				r.expected[item.source] = true
			}
		}
	}
}

// merge adds a connection that did not come about. Apps try again and again:
// that is one entry with a count, or it would push out everything else.
func (r *recorder) merge(c *Connection) *Connection {
	for i := len(r.ended) - 1; i >= 0; i-- {
		old := r.ended[i]
		if old.Count > 0 && old.App == c.App && old.Host == c.Host && old.Address == c.Address && old.Port == c.Port &&
			old.Network == c.Network && old.Exit == c.Exit && old.Rule == c.Rule && old.Payload == c.Payload {
			old.Count++
			old.Error, old.End, old.Via = c.Error, c.End, c.Via
			r.moveUp(old)
			return old
		}
	}
	r.lastID++
	c.ID, c.Count = "f"+strconv.FormatUint(r.lastID, 10), 1
	r.keep(c)
	return c
}

func newEnded(network, app, destination, rule, payload string, now time.Time) *Connection {
	c := &Connection{
		Network: strings.ToLower(network),
		App:     app,
		Rule:    rule,
		Payload: payload,
		Start:   milliseconds(now),
	}
	c.End = c.Start

	host := destination
	if i := strings.LastIndexByte(destination, ':'); i >= 0 {
		host = strings.Trim(destination[:i], "[]")
		c.Port, _ = strconv.Atoi(destination[i+1:])
	}
	if _, err := netip.ParseAddr(host); err == nil {
		c.Address = host
	} else {
		c.Host = strings.TrimSuffix(host, ".")
	}
	return c
}

// sourceOf is the source of a connection as the log writes it.
func sourceOf(m *C.Metadata) string {
	if m.Type == C.INNER {
		return strings.ToUpper(m.NetWork.String()) + " " + C.MihomoName
	}
	return strings.ToUpper(m.NetWork.String()) + " " + m.SourceAddress()
}

func rejects(exit string) bool {
	return exit == "REJECT" || exit == "REJECT-DROP"
}

// exitOf is the node of a chain, which runs back from it to what the rule named.
func exitOf(chain C.Chain) string {
	if len(chain) == 0 {
		return ""
	}
	return chain[0]
}

// splitChain reads a chain as the log writes it: NODE or GROUP[NODE].
func splitChain(chain string) (exit, via string) {
	if i := strings.LastIndexByte(chain, '['); i > 0 && strings.HasSuffix(chain, "]") {
		return chain[i+1 : len(chain)-1], chain[:i]
	}
	return chain, ""
}

// selected follows a group to the node it has selected; via is the group.
func selected(name string) (exit, via string) {
	exit = name
	proxies := tunnel.Proxies()
	for range 8 {
		p := proxies[exit]
		if p == nil {
			break
		}
		group, ok := p.Adapter().(outboundgroup.ProxyGroup)
		if !ok || group.Now() == "" {
			break
		}
		exit, via = group.Now(), name
	}
	return exit, via
}

func milliseconds(t time.Time) int64 {
	return t.UnixNano() / int64(time.Millisecond)
}

// QueryClosedConnections lists connections that have ended or did not come
// about, the newest first.
func QueryClosedConnections() []*Connection {
	r := recorded
	r.mu.Lock()
	defer r.mu.Unlock()

	r.look()

	list := make([]*Connection, 0, len(r.ended))
	for i := len(r.ended) - 1; i >= 0; i-- {
		c := *r.ended[i]
		list = append(list, &c)
	}
	return list
}

// TakeUsage hands over what was sent and received since the last call. Whoever
// calls it keeps it: it is gone from here.
func TakeUsage() []*Usage {
	r := recorded
	r.mu.Lock()
	defer r.mu.Unlock()

	r.look()

	list := make([]*Usage, 0, len(r.usage))
	for _, sum := range r.usage {
		list = append(list, sum)
	}
	r.usage = map[usageKey]*Usage{}
	return list
}
