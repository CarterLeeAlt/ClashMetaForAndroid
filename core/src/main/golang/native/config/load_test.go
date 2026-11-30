package config

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"testing"

	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel"
)

func TestResetAndNewLoadInvalidateQueuedConfiguration(t *testing.T) {
	profile := t.TempDir()
	C.SetHomeDir(profile)
	err := os.WriteFile(filepath.Join(profile, "config.yaml"), []byte("proxies: [{name: Local, type: direct}]\nproxy-groups: [{name: Keep, type: select, proxies: [Local]}]\nrules: [\"MATCH,DIRECT\"]\n"), 0600)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(LoadDefault)
	queued := BeginLoad()
	LoadDefault()
	if err := Load(profile, queued); !errors.Is(err, context.Canceled) {
		t.Fatalf("reset did not cancel queued load: %v", err)
	}
	if tunnel.Proxies()["Keep"] != nil {
		t.Fatal("stale load changed the reset core")
	}
	older := BeginLoad()
	newer := BeginLoad()
	if err := Load(profile, older); !errors.Is(err, context.Canceled) {
		t.Fatalf("new load did not supersede older request: %v", err)
	}
	if err := Load(profile, newer); err != nil {
		t.Fatal(err)
	}
	if tunnel.Proxies()["Keep"] == nil {
		t.Fatal("current configuration was not applied")
	}
}
