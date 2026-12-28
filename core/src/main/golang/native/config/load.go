package config

import (
	"os"
	P "path"
	"runtime"
	"strings"
	"sync"

	"cfa/native/app"
	"cfa/native/routing"
	"cfa/native/tailnet"
	"cfa/native/tsubasa"
	"cfa/native/tunnel"

	"github.com/metacubex/mihomo/common/yaml"
	mode "github.com/metacubex/mihomo/component/process"
	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/hub"
	"github.com/metacubex/mihomo/log"
)

func logDns(cfg *config.RawConfig) {
	bytes, err := yaml.Marshal(&cfg.DNS)
	if err != nil {
		log.Warnln("Marshal dns: %s", err.Error())

		return
	}

	log.Infoln("dns:")

	for _, line := range strings.Split(string(bytes), "\n") {
		log.Infoln("  %s", line)
	}
}

func UnmarshalAndPatch(profilePath string) (*config.RawConfig, error) {
	rawConfig, _, err := unmarshalAndPatch(profilePath)

	return rawConfig, err
}

func unmarshalAndPatch(profilePath string) (*config.RawConfig, []*tsubasa.Spec, error) {
	configPath := P.Join(profilePath, "config.yaml")

	configData, err := os.ReadFile(configPath)
	if err != nil {
		return nil, nil, err
	}

	rawConfig, err := config.UnmarshalRawConfig(configData)
	if err != nil {
		return nil, nil, err
	}

	if err := patchUnifiedDelay(rawConfig, configData); err != nil {
		return nil, nil, err
	}

	specs, err := patchTsubasa(rawConfig, configData)
	if err != nil {
		return nil, nil, err
	}

	if err := process(rawConfig, profilePath); err != nil {
		return nil, nil, err
	}

	return rawConfig, specs, nil
}

// patchUnifiedDelay has the core's checks measure a round trip, without the
// handshakes before it, unless the profile says otherwise. An override comes
// after it and has the last word.
func patchUnifiedDelay(cfg *config.RawConfig, configData []byte) error {
	var block struct {
		UnifiedDelay *bool `yaml:"unified-delay"`
	}
	if err := yaml.Unmarshal(configData, &block); err != nil {
		return err
	}
	if block.UnifiedDelay == nil {
		cfg.UnifiedDelay = true
	}

	return nil
}

// patchTsubasa reads the tsubasa nodes the profile has, all of them before any
// is added, and adds the socks5 proxy each of them is reached by. The proxy of a
// single tsubasa block is left out when the profile has one of that name: its
// own way of saying how the block is reached. A list has no such exception, and
// Read has refused it.
func patchTsubasa(cfg *config.RawConfig, configData []byte) ([]*tsubasa.Spec, error) {
	taken := map[string]bool{}
	for _, list := range [][]map[string]any{cfg.Proxy, cfg.ProxyGroup} {
		for _, p := range list {
			if name, _ := p["name"].(string); name != "" {
				taken[name] = true
			}
		}
	}

	specs, err := tsubasa.Read(configData, taken)
	if err != nil {
		return nil, err
	}

	proxies := make([]map[string]any, 0, len(specs))
	for _, spec := range specs {
		proxy, err := spec.Proxy()
		if err != nil {
			return nil, err
		}
		if !hasProxy(cfg, spec.ProxyName()) {
			proxies = append(proxies, proxy)
		}
	}
	cfg.Proxy = append(cfg.Proxy, proxies...)

	return specs, nil
}

func hasProxy(cfg *config.RawConfig, name string) bool {
	for _, p := range cfg.Proxy {
		if n, _ := p["name"].(string); n == name {
			return true
		}
	}

	return false
}

func Parse(rawConfig *config.RawConfig) (*config.Config, error) {
	cfg, err := config.ParseRawConfig(rawConfig)
	if err != nil {
		return nil, err
	}

	return cfg, nil
}

// loaded is the profile the core runs, with the user's own rules in it.
var loaded struct {
	sync.Mutex
	path    string
	routing *routing.File
}

func Load(path string) error {
	loaded.Lock()
	defer loaded.Unlock()

	rawCfg, specs, err := unmarshalAndPatch(path)
	if err != nil {
		log.Errorln("Load %s: %s", path, err.Error())

		return err
	}

	// Only here, and not when a subscription is fetched and checked: the user's
	// rules must not keep an update from coming in.
	rules, err := routing.Read(routing.PathOf(path))
	if err != nil {
		log.Errorln("Load %s: %s", path, err.Error())

		return err
	}
	if report := routing.Apply(rawCfg, rules); report.Apps+report.Sites+len(report.Invalid) > 0 {
		log.Infoln("[ROUTING] %s", report.String())
	}

	// The usage is counted by app. Without this only connections that got as far
	// as an app's rule would have one, and those that fail would not.
	if rawCfg.FindProcessMode == mode.FindProcessStrict {
		rawCfg.FindProcessMode = mode.FindProcessAlways
	}

	logDns(rawCfg)

	cfg, err := Parse(rawCfg)
	if err != nil {
		log.Errorln("Load %s: %s", path, err.Error())

		return err
	}

	// like hub.Parse()
	hub.ApplyConfig(cfg)

	tsubasa.Apply(specs)
	tailnet.Apply(cfg.Proxies)

	if loaded.path == path {
		if changed := routing.Changed(loaded.routing, rules); changed != nil {
			tunnel.CloseConnections(changed)
		}
	} else {
		tunnel.ResetDelays()
	}
	loaded.path, loaded.routing = path, rules

	app.ApplySubtitlePattern(rawCfg.ClashForAndroid.UiSubtitlePattern)

	runtime.GC()

	return nil
}

// QueryRouting describes the profile in path to the settings pages.
func QueryRouting(path string) (*routing.Info, error) {
	rawCfg, err := UnmarshalAndPatch(path)
	if err != nil {
		return nil, err
	}

	return routing.Describe(rawCfg), nil
}

// QuerySecrets lists what a log of the profile in path must not be passed on with.
func QuerySecrets(path string) []string {
	rawCfg, specs, err := unmarshalAndPatch(path)
	if err != nil {
		return []string{}
	}

	var more []string
	for _, spec := range specs {
		more = append(more, spec.Secrets()...)
	}

	return routing.Secrets(rawCfg, more...)
}

func LoadDefault() {
	loaded.Lock()
	defer loaded.Unlock()

	loaded.path, loaded.routing = "", nil

	cfg, err := config.Parse([]byte{})
	if err != nil {
		panic(err.Error())
	}

	hub.ApplyConfig(cfg)

	tsubasa.Apply(nil)
	tailnet.Apply(nil)
}
