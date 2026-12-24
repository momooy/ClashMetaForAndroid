package tunnel

import (
	"sort"
	"strings"
	"time"

	"github.com/metacubex/mihomo/tunnel/statistic"
)

// Connection is a connection as the connections page shows it.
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

	End   int64  `json:"end,omitempty"`   // when it ended, if it has
	Error string `json:"error,omitempty"` // why it did not come about
	Count int    `json:"count,omitempty"` // how often it did not, for failures and rejections

	started time.Time
}

// QueryConnections lists the open connections, the newest first.
func QueryConnections() []*Connection {
	r := recorded
	r.mu.Lock()
	defer r.mu.Unlock()

	r.look()

	list := make([]*Connection, 0, len(r.open))
	for info, known := range r.open {
		if known.ended == nil && known.app != CoreApp {
			list = append(list, describeConnection(info, known.app))
		}
	}

	sort.Slice(list, func(i, j int) bool {
		if !list[i].started.Equal(list[j].started) {
			return list[i].started.After(list[j].started)
		}
		return list[i].ID < list[j].ID
	})

	return list
}

func describeConnection(info *statistic.TrackerInfo, app string) *Connection {
	m := info.Metadata
	c := &Connection{
		ID:       info.UUID.String(),
		Network:  m.NetWork.String(),
		App:      app,
		Host:     strings.TrimSuffix(m.RuleHost(), "."),
		Port:     int(m.DstPort),
		Rule:     info.Rule,
		Payload:  info.RulePayload,
		Upload:   info.UploadTotal.Load(),
		Download: info.DownloadTotal.Load(),
		Start:    milliseconds(info.Start),
		started:  info.Start,
	}
	if m.DstIP.IsValid() {
		c.Address = m.DstIP.String()
	}
	c.Exit = exitOf(info.Chain)
	if n := len(info.Chain); n > 1 {
		c.Via = info.Chain[n-1]
	}
	return c
}

// CloseConnection closes one connection; the app may open it again.
func CloseConnection(id string) {
	if c := statistic.DefaultManager.Get(id); c != nil {
		_ = c.Close()
	}
}
