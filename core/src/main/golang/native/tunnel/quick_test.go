package tunnel

import (
	"slices"
	"testing"

	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/hub/executor"
)

const quickProfile = `
log-level: silent
dns: {enable: false}
proxies:
  - {name: A, type: socks5, server: 127.0.0.1, port: 9}
  - {name: B, type: socks5, server: 127.0.0.1, port: 9}
  - {name: C, type: socks5, server: 127.0.0.1, port: 9}
proxy-groups:
  - {name: GOOGLE, type: select, proxies: [A, B]}
  - {name: Auto, type: url-test, proxies: [A, B], url: "http://127.0.0.1:9/", interval: 0, lazy: true}
  - {name: Secret, type: select, hidden: true, proxies: [A, B]}
  - {name: PROXY, type: select, proxies: [B, Auto, C, REJECT, DIRECT]}
`

func loadQuick(t *testing.T, rest string) {
	t.Helper()
	raw, err := config.UnmarshalRawConfig([]byte(quickProfile + rest))
	if err != nil {
		t.Fatal(err)
	}
	c, err := config.ParseRawConfig(raw)
	if err != nil {
		t.Fatal(err)
	}
	executor.ApplyConfig(c, true)
}

func TestQueryQuick(t *testing.T) {
	const rules = `
rules:
  - PROCESS-NAME,com.a,GOOGLE
  - PROCESS-NAME,com.b,GOOGLE
  - DOMAIN-SUFFIX,google.com,GOOGLE
  - DOMAIN-SUFFIX,example.org,PROXY
  - DOMAIN-SUFFIX,example.net,PROXY
  - MATCH,`

	loadQuick(t, "mode: rule"+rules+"PROXY")
	q := QueryQuick("")
	if q.Group != "PROXY" || q.Now != "B" || !slices.Equal(q.Nodes, []string{"B", "Auto", "C", "DIRECT"}) {
		t.Fatalf("not the group of the last rule, or not its nodes: %+v", q)
	}
	if !slices.Equal(q.Groups, []string{"GOOGLE", "PROXY"}) {
		t.Fatalf("groups %v", q.Groups)
	}
	if !PatchSelector("PROXY", "C") {
		t.Fatal("no switch")
	}
	if q = QueryQuick(""); q.Now != "C" {
		t.Fatalf("still at %s", q.Now)
	}

	// The user's own choice counts for as long as there is such a group.
	if q = QueryQuick("GOOGLE"); q.Group != "GOOGLE" || q.Now != "A" {
		t.Fatalf("%+v", q)
	}
	for _, not := range []string{"Gone", "Auto", "Secret", "A"} {
		if q = QueryQuick(not); q.Group != "PROXY" {
			t.Fatalf("%s: %+v", not, q)
		}
	}

	// Nothing to choose at the end of the rules: the group named by most of them.
	// Rules for single apps are the user's own and say nothing about the rest.
	for _, end := range []string{"DIRECT", "Auto"} {
		loadQuick(t, "mode: rule"+rules+end)
		if q = QueryQuick(""); q.Group != "PROXY" {
			t.Fatalf("%s: %+v", end, q)
		}
	}

	loadQuick(t, "mode: global"+rules+"PROXY")
	if q = QueryQuick(""); q.Group != "GLOBAL" || len(q.Nodes) == 0 || slices.Contains(q.Nodes, "REJECT") {
		t.Fatalf("%+v", q)
	}

	loadQuick(t, "mode: direct"+rules+"PROXY")
	if q = QueryQuick(""); q.Group != "" || len(q.Nodes) != 0 || len(q.Groups) != 0 {
		t.Fatalf("%+v", q)
	}
}
