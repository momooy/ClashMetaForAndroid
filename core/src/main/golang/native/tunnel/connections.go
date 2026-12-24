package tunnel

import (
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/metacubex/mihomo/component/process"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

// Connection is an open connection as the connections page shows it.
type Connection struct {
	ID       string `json:"id"`
	Network  string `json:"network"`
	App      string `json:"app"`  // the package behind it, if Android can tell
	Host     string `json:"host"` // empty when only the address is known
	Address  string `json:"address"`
	Port     int    `json:"port"`
	Rule     string `json:"rule"`
	Payload  string `json:"payload"`
	Exit     string `json:"exit"` // the node it leaves by
	Via      string `json:"via"`  // the group that chose the node, if one did
	Upload   int64  `json:"upload"`
	Download int64  `json:"download"`
	Start    int64  `json:"start"`

	started time.Time
}

// The core looks for the app behind a connection only when a rule asks. For the
// others it is looked up here, once each, as Android can still tell while the
// connection is open.
var (
	askedLock sync.Mutex
	askedApps = map[string]string{}
)

// QueryConnections lists the open connections, the newest first.
func QueryConnections() []*Connection {
	askedLock.Lock()
	defer askedLock.Unlock()

	list := []*Connection{}
	asked := map[string]string{}

	statistic.DefaultManager.Range(func(c statistic.Tracker) bool {
		if info := c.Info(); info != nil && info.Metadata != nil && info.Metadata.Type != C.INNER {
			c := describeConnection(info)
			if c.App == "" {
				app, ok := askedApps[c.ID]
				if !ok {
					app, _ = process.FindPackageName(info.Metadata)
				}
				asked[c.ID] = app
				c.App = app
			}
			list = append(list, c)
		}
		return true
	})

	askedApps = asked

	sort.Slice(list, func(i, j int) bool {
		if !list[i].started.Equal(list[j].started) {
			return list[i].started.After(list[j].started)
		}
		return list[i].ID < list[j].ID
	})

	return list
}

func describeConnection(info *statistic.TrackerInfo) *Connection {
	m := info.Metadata
	c := &Connection{
		ID:       info.UUID.String(),
		Network:  m.NetWork.String(),
		App:      m.Process,
		Host:     strings.TrimSuffix(m.RuleHost(), "."),
		Port:     int(m.DstPort),
		Rule:     info.Rule,
		Payload:  info.RulePayload,
		Upload:   info.UploadTotal.Load(),
		Download: info.DownloadTotal.Load(),
		Start:    info.Start.UnixNano() / int64(time.Millisecond),
		started:  info.Start,
	}
	if m.DstIP.IsValid() {
		c.Address = m.DstIP.String()
	}
	// The chain runs from the node back to what the rule named.
	if n := len(info.Chain); n > 0 {
		c.Exit = info.Chain[0]
		if n > 1 {
			c.Via = info.Chain[n-1]
		}
	}
	return c
}

// CloseConnection closes one connection; the app may open it again.
func CloseConnection(id string) {
	if c := statistic.DefaultManager.Get(id); c != nil {
		_ = c.Close()
	}
}
