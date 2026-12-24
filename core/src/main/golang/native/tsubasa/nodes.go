package tsubasa

import (
	"errors"
	"fmt"
	"net"
	"regexp"
	"strconv"
	"strings"

	"github.com/AFK-in-RL/yamabiko/mobile"

	"github.com/metacubex/mihomo/common/yaml"
)

// ListKey is the profile's key for several nodes:
//
//	tsubasa-nodes:
//	  - name: jp                      # required, and no other proxy's
//	    server: 192.0.2.10:15300
//	    password: "the tunnel's password"
//	    listen: 127.0.0.1:7899        # required, and no other node's port
//	  - name: jp-quic
//	    server: 192.0.2.10:443
//	    password: "the other tunnel's password"
//	    listen: 127.0.0.1:7900
//	    config: |
//	      look = "quic"
//	      look-name = "example.com"
//
// The fields are those of the tsubasa block. Unlike the block, a node that
// could not run fails the profile when it is read, before anything of it is
// applied: everything but the exit's answer is known then.
const ListKey = "tsubasa-nodes"

// Read is the tsubasa nodes a profile asks for. taken are the names the
// profile's own proxies and groups have. No error says what a password, or a
// line of a node's settings, is.
func Read(profile []byte, taken map[string]bool) ([]*Spec, error) {
	var block struct {
		One  *Spec `yaml:"tsubasa"`
		List *list `yaml:"tsubasa-nodes"`
	}
	if err := yaml.Unmarshal(profile, &block); err != nil {
		return nil, err
	}

	switch {
	case block.One != nil && block.List != nil:
		return nil, fmt.Errorf("the profile has both tsubasa and %s: leave one of them out", ListKey)
	case block.One != nil:
		if _, _, err := block.One.ListenAddr(); err != nil {
			return nil, err
		}

		return []*Spec{block.One}, nil
	case block.List != nil:
		return block.List.check(taken)
	}

	return nil, nil
}

// list is the nodes as the profile has them. It reads whatever is there, for
// check to say what is wrong with it: the YAML package quotes what it cannot
// read, and that can be a password.
type list struct {
	entries []entry
	bad     bool
}

type entry struct {
	fields map[string]scalar
	bad    bool
}

type scalar struct {
	text string
	bad  bool
}

func (l *list) UnmarshalYAML(unmarshal func(any) error) error {
	l.bad = unmarshal(&l.entries) != nil

	return nil
}

func (e *entry) UnmarshalYAML(unmarshal func(any) error) error {
	e.bad = unmarshal(&e.fields) != nil

	return nil
}

func (s *scalar) UnmarshalYAML(unmarshal func(any) error) error {
	s.bad = unmarshal(&s.text) != nil

	return nil
}

func (l *list) check(taken map[string]bool) ([]*Spec, error) {
	if l.bad {
		return nil, fmt.Errorf("%s: is not a list", ListKey)
	}

	specs := make([]*Spec, 0, len(l.entries))
	names, ports := map[string]int{}, map[int]int{}
	for i, e := range l.entries {
		n := i + 1
		fail := func(name, field string, err error) error {
			if name != "" {
				name = fmt.Sprintf(" (%s)", name)
			}

			return fmt.Errorf("%s: node %d%s: %s: %w", ListKey, n, name, field, err)
		}

		spec, field, err := e.spec()
		if err != nil {
			return nil, fail(spec.Name, field, err)
		}
		if other, ok := names[spec.Name]; ok {
			return nil, fail(spec.Name, "name", fmt.Errorf("node %d has it already", other))
		}
		if taken[spec.Name] || builtin[spec.Name] {
			return nil, fail(spec.Name, "name", errors.New("another proxy or group of the profile has it already"))
		}
		_, port, err := spec.listenAddr()
		if err != nil {
			return nil, fail(spec.Name, "listen", errors.New(strings.TrimPrefix(err.Error(), "listen ")))
		}
		if other, ok := ports[port]; ok {
			return nil, fail(spec.Name, "listen", fmt.Errorf("node %d has port %d already", other, port))
		}
		if field, err := spec.checkConfig(); err != nil {
			return nil, fail(spec.Name, field, err)
		}
		names[spec.Name], ports[port] = n, n
		specs = append(specs, spec)
	}

	return specs, nil
}

// builtin are the names the core gives itself.
var builtin = map[string]bool{
	"DIRECT": true, "REJECT": true, "REJECT-DROP": true, "COMPATIBLE": true,
	"PASS": true, "PASS-RULE": true, "GLOBAL": true,
}

// spec is the entry as a Spec, with a name; or the field that is wrong, and why.
func (e *entry) spec() (*Spec, string, error) {
	spec := &Spec{Name: strings.TrimSpace(e.fields["name"].text)}
	if e.bad || len(e.fields) == 0 {
		return spec, "fields", errors.New("is not a set of fields, or has one twice")
	}
	known := map[string]*string{
		"name": &spec.Name, "server": &spec.Server, "password": &spec.Password, "listen": &spec.Listen, "config": &spec.Config,
	}
	for key, v := range e.fields {
		to, ok := known[key]
		if !ok {
			return spec, "fields", fmt.Errorf("%q is not one of name, server, password, listen and config", key)
		}
		if v.bad {
			return spec, key, errors.New("is not a text")
		}
		*to = v.text
	}
	if spec.Name = strings.TrimSpace(spec.Name); spec.Name == "" {
		return spec, "name", errors.New("is missing")
	}
	if strings.TrimSpace(spec.Listen) == "" {
		return spec, "listen", errors.New("is missing: every node needs a port of its own, as 127.0.0.1:7900")
	}

	return spec, "", nil
}

// checkConfig is whether yamabiko will take what the node says, but for what
// the exit answers.
func (s *Spec) checkConfig() (field string, err error) {
	if server := strings.TrimSpace(s.Server); server != "" {
		host, port, err := net.SplitHostPort(server)
		if err != nil {
			return "server", errors.New("is not host:port")
		}
		if n, err := strconv.Atoi(port); err != nil || n <= 0 || n > 65535 || host == "" {
			return "server", errors.New("is not host:port")
		}
	} else if !reExits.MatchString(s.Config) {
		return "server", errors.New("is missing")
	}
	if s.Password == "" && !rePass.MatchString(s.Config) {
		return "password", errors.New("is missing")
	}
	text, err := s.TOML()
	if err == nil {
		err = mobile.CheckProxy(text)
	}
	if err != nil {
		return "config", errors.New(s.withoutValues(err.Error()))
	}

	return "", nil
}

var (
	reGoQuoted = regexp.MustCompile("(key )?(\"(?:[^\"\\\\]|\\\\.)*\"|`[^`]*`)")
	reKey      = regexp.MustCompile(`^[A-Za-z][A-Za-z0-9_.-]{0,31}$`)
)

// withoutValues is what yamabiko said of a configuration with nothing of the
// configuration in it but the names of keys: it quotes what it cannot read.
func (s *Spec) withoutValues(text string) string {
	text = reGoQuoted.ReplaceAllStringFunc(text, func(m string) string {
		if quoted, ok := strings.CutPrefix(m, "key "); ok {
			if key, err := strconv.Unquote(quoted); err == nil && reKey.MatchString(key) {
				return m
			}

			return "key ***"
		}

		return "***"
	})

	return s.withoutPasswords(text)
}

// withoutPasswords is a line for the log.
func (s *Spec) withoutPasswords(line string) string {
	for _, p := range s.passwords() {
		if len(p) >= 4 {
			line = strings.ReplaceAll(line, p, "***")
		}
	}

	return line
}
