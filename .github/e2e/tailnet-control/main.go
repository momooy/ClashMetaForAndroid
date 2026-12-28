// tailnet-control stands for login.tailscale.com in the tests: tailscale's own
// server for tests, which has every node log in at a link. Opening the link is
// the login.
package main

import (
	"flag"
	"fmt"
	"log"
	"net/http"
	"strings"
	"time"

	"tailscale.com/tailcfg"
	"tailscale.com/tstest/integration/testcontrol"
)

func main() {
	listen := flag.String("listen", "127.0.0.1:8900", "")
	base := flag.String("base", "http://127.0.0.1:8900", "what the nodes call this server")
	flag.Parse()

	s := &testcontrol.Server{
		RequireAuth: true, ExplicitBaseURL: *base, AllNodesSameUser: true,
		DERPMap: &tailcfg.DERPMap{OmitDefaultRegions: true},
		Logf:    func(string, ...any) {},
	}
	h := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case strings.HasPrefix(r.URL.Path, "/auth/"):
			for _, n := range s.AllNodes() {
				n.KeyExpiry = time.Time{} // it would pass to the new key
				s.UpdateNode(n)
			}
			done := s.CompleteAuth(*base + r.URL.Path)
			fmt.Fprintln(w, "logged in:", done)
			fmt.Println("login", done)
		case r.URL.Path == "/test/nodes":
			fmt.Fprintln(w, s.NumNodes(), s.NumRegisterRequests(), s.InServeMap())
		case r.URL.Path == "/test/expire":
			for _, n := range s.AllNodes() {
				n.KeyExpiry = time.Now().Add(-time.Minute)
				s.UpdateNode(n)
			}
			s.SetExpireAllNodes(false) // only tells the nodes of it
			fmt.Fprintln(w, "expired")
		case r.URL.Path == "/favicon.ico": // a browser's own idea, at which the server would end
			http.NotFound(w, r)
		default:
			s.ServeHTTP(w, r)
		}
	})
	fmt.Println("listening on", *listen)
	log.Fatal(http.ListenAndServe(*listen, h))
}
