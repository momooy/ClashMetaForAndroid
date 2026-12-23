package config

import (
	"os"
	P "path"
	"runtime"
	"strings"

	"cfa/native/app"
	"cfa/native/tsubasa"

	"github.com/metacubex/mihomo/common/yaml"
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

func unmarshalAndPatch(profilePath string) (*config.RawConfig, *tsubasa.Spec, error) {
	configPath := P.Join(profilePath, "config.yaml")

	configData, err := os.ReadFile(configPath)
	if err != nil {
		return nil, nil, err
	}

	rawConfig, err := config.UnmarshalRawConfig(configData)
	if err != nil {
		return nil, nil, err
	}

	spec, err := patchTsubasa(rawConfig, configData)
	if err != nil {
		return nil, nil, err
	}

	if err := process(rawConfig, profilePath); err != nil {
		return nil, nil, err
	}

	return rawConfig, spec, nil
}

// patchTsubasa reads the profile's tsubasa block, if it has one, and adds the
// socks5 proxy it describes unless the profile has a proxy of that name.
func patchTsubasa(cfg *config.RawConfig, configData []byte) (*tsubasa.Spec, error) {
	var block struct {
		Tsubasa *tsubasa.Spec `yaml:"tsubasa"`
	}
	if err := yaml.Unmarshal(configData, &block); err != nil {
		return nil, err
	}
	spec := block.Tsubasa
	if spec == nil {
		return nil, nil
	}

	proxy, err := spec.Proxy()
	if err != nil {
		return nil, err
	}

	for _, p := range cfg.Proxy {
		if name, _ := p["name"].(string); name == spec.ProxyName() {
			return spec, nil
		}
	}
	cfg.Proxy = append(cfg.Proxy, proxy)

	return spec, nil
}

func Parse(rawConfig *config.RawConfig) (*config.Config, error) {
	cfg, err := config.ParseRawConfig(rawConfig)
	if err != nil {
		return nil, err
	}

	return cfg, nil
}

func Load(path string) error {
	rawCfg, spec, err := unmarshalAndPatch(path)
	if err != nil {
		log.Errorln("Load %s: %s", path, err.Error())

		return err
	}

	logDns(rawCfg)

	cfg, err := Parse(rawCfg)
	if err != nil {
		log.Errorln("Load %s: %s", path, err.Error())

		return err
	}

	// like hub.Parse()
	hub.ApplyConfig(cfg)

	tsubasa.Apply(spec)

	app.ApplySubtitlePattern(rawCfg.ClashForAndroid.UiSubtitlePattern)

	runtime.GC()

	return nil
}

func LoadDefault() {
	cfg, err := config.Parse([]byte{})
	if err != nil {
		panic(err.Error())
	}

	hub.ApplyConfig(cfg)

	tsubasa.Apply(nil)
}
