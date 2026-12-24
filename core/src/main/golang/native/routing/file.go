// Package routing merges the user's own per-app and per-site exits, kept on the
// phone beside the profiles, into a profile as it is loaded.
//
// The subscription's file is never written to: every load reads it afresh and
// puts the user's rules in front of the subscription's (see Apply for where),
// so an updated subscription keeps the user's settings and no rule is added
// twice.
package routing

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"net/netip"
	"os"
	P "path"
	"regexp"
	"strings"
)

// Version is the format of the settings file.
const Version = 1

const (
	TargetProxy  = "proxy"  // a node or a group of the profile, by name
	TargetDirect = "direct" // through the VPN's core, but through no node
	TargetReject = "reject"
)

const (
	SiteDomain = "domain" // that host only
	SiteSuffix = "suffix" // that domain and everything under it
	SiteCIDR   = "cidr"   // addresses; matches connections made to a bare IP
)

// Target is where matching traffic goes.
type Target struct {
	Type string `json:"type"`
	Name string `json:"name,omitempty"`
}

// App is one app's setting; its key in File.Apps is the package name.
type App struct {
	Target Target `json:"target"`
	// UidName is the name the core knows the app's uid by when that is not the
	// package name: apps that share a uid are known by their sharedUserId.
	UidName string `json:"uidName,omitempty"`
}

// Site is one website rule.
type Site struct {
	Type    string `json:"type"`
	Value   string `json:"value"`
	Target  Target `json:"target"`
	Enabled bool   `json:"enabled"`
}

// File is the settings of one profile.
type File struct {
	Version int            `json:"version"`
	Apps    map[string]App `json:"apps"`
	Sites   []Site         `json:"sites"`
}

// PathOf is where the settings of the profile in profileDir
// (<files>/imported/<uuid>) are kept: <files>/routing/<uuid>.json.
func PathOf(profileDir string) string {
	profileDir = P.Clean(profileDir)

	return P.Join(P.Dir(P.Dir(profileDir)), "routing", P.Base(profileDir)+".json")
}

// Read reads a settings file. No file is no settings; a file that cannot be
// understood is an error, since going on without it would send traffic to exits
// the user did not choose.
func Read(path string) (*File, error) {
	data, err := os.ReadFile(path)
	if errors.Is(err, fs.ErrNotExist) {
		return &File{Version: Version}, nil
	}
	if err != nil {
		return nil, fmt.Errorf("routing settings: %w", err)
	}

	f := &File{}
	if err := json.Unmarshal(data, f); err != nil {
		return nil, fmt.Errorf("routing settings are damaged: %w", err)
	}
	if f.Version > Version {
		return nil, fmt.Errorf("routing settings are of a newer version (%d)", f.Version)
	}

	return f, nil
}

var (
	rePackage = regexp.MustCompile(`^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)*$`)
	reLabel   = regexp.MustCompile(`^[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?$`)
)

// CheckPackage says whether name can stand in a rule as an app.
func CheckPackage(name string) error {
	if len(name) > 255 || !rePackage.MatchString(name) {
		return fmt.Errorf("bad package name %q", name)
	}
	return nil
}

// CheckSite says whether a site's value can stand in a rule of its type. The
// value must be in its normal form already: lower case, punycode, no dot at
// either end.
func CheckSite(typ, value string) error {
	switch typ {
	case SiteDomain, SiteSuffix:
		if value == "" || len(value) > 253 {
			return fmt.Errorf("bad domain %q", value)
		}
		for _, label := range strings.Split(value, ".") {
			if !reLabel.MatchString(label) {
				return fmt.Errorf("bad domain %q", value)
			}
		}
		if _, err := netip.ParseAddr(value); err == nil {
			return fmt.Errorf("%q is an address, not a domain", value)
		}
		return nil
	case SiteCIDR:
		p, err := netip.ParsePrefix(value)
		if err != nil {
			return fmt.Errorf("bad address range %q", value)
		}
		if p.Addr().Zone() != "" || p.Addr().Is4In6() {
			return fmt.Errorf("bad address range %q", value)
		}
		return nil
	}
	return fmt.Errorf("bad site type %q", typ)
}

// usableName says whether a node's name can be written as a rule's target: the
// rule syntax splits at commas and trims spaces.
func usableName(name string) bool {
	return name != "" && name == strings.Trim(name, " ") && !strings.ContainsAny(name, ",\r\n\x00")
}
