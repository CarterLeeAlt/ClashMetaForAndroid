package config

import (
	"context"
	"os"
	P "path"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"

	"cfa/native/app"
	"cfa/native/tunnel"

	"github.com/metacubex/mihomo/common/yaml"
	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/hub"
	"github.com/metacubex/mihomo/log"
)

var loadGeneration atomic.Uint64
var applyMutex sync.Mutex

// BeginLoad is called before dispatching the asynchronous native load.
func BeginLoad() uint64 {
	return loadGeneration.Add(1)
}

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
	configPath := P.Join(profilePath, "config.yaml")

	configData, err := os.ReadFile(configPath)
	if err != nil {
		return nil, err
	}

	rawConfig, err := config.UnmarshalRawConfig(configData)
	if err != nil {
		return nil, err
	}

	if err := process(rawConfig, profilePath); err != nil {
		return nil, err
	}

	return rawConfig, nil
}

func Parse(rawConfig *config.RawConfig) (*config.Config, error) {
	cfg, err := config.ParseRawConfig(rawConfig)
	if err != nil {
		return nil, err
	}

	return cfg, nil
}

func Load(path string, generation uint64) error {
	rawCfg, err := UnmarshalAndPatch(path)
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
	applyMutex.Lock()
	defer applyMutex.Unlock()
	if generation != loadGeneration.Load() {
		return context.Canceled
	}
	tunnel.ResetProxyDelayTests()
	hub.ApplyConfig(cfg)

	app.ApplySubtitlePattern(rawCfg.ClashForAndroid.UiSubtitlePattern)

	runtime.GC()

	return nil
}

func LoadDefault() {
	applyMutex.Lock()
	defer applyMutex.Unlock()
	loadGeneration.Add(1)
	cfg, err := config.Parse([]byte{})
	if err != nil {
		panic(err.Error())
	}

	tunnel.ResetProxyDelayTests()
	hub.ApplyConfig(cfg)
}
