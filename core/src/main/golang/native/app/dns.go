package app

import (
	"strings"

	"github.com/metacubex/mihomo/component/resolver"
)

// NotifyNetworkChanged normalizes the bridge input and dispatches to the platform DNS functions.
func NotifyNetworkChanged(
	state int, generationChanged bool, dnsList string,
	applyNetworkState func(resolver.NetworkState, []string), updateSystemDNS func([]string),
) {
	var addrs []string
	seen := make(map[string]struct{})
	for _, addr := range strings.Split(dnsList, ",") {
		addr = strings.TrimSpace(addr)
		if addr == "" {
			continue
		}
		if _, duplicate := seen[addr]; duplicate {
			continue
		}
		seen[addr] = struct{}{}
		addrs = append(addrs, addr)
	}
	if !generationChanged {
		updateSystemDNS(addrs)
		return
	}
	var networkState resolver.NetworkState
	switch state {
	case 1:
		networkState = resolver.NetworkStateAvailable
	case 2:
		networkState = resolver.NetworkStateOffline
	default:
		networkState = resolver.NetworkStateUnknown
	}
	applyNetworkState(networkState, addrs)
}
