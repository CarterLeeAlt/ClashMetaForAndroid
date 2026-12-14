package app

import (
	"reflect"
	"testing"

	"github.com/metacubex/mihomo/component/resolver"
)

func TestNotifyNetworkChanged(t *testing.T) {
	cleanDNS := []string{"192.0.2.53:53", "[2001:db8::53]:53"}
	const repeatedDNS = " , 192.0.2.53:53,,[2001:db8::53]:53,192.0.2.53:53, "
	for _, test := range []struct {
		name              string
		state             int
		generationChanged bool
		dns               string
		wantState         resolver.NetworkState
		wantDNS           []string
	}{
		{"unknown", 0, true, "", resolver.NetworkStateUnknown, nil},
		{"available", 1, true, repeatedDNS, resolver.NetworkStateAvailable, cleanDNS},
		{"offline", 2, true, " , , ", resolver.NetworkStateOffline, nil},
		{"negative state", -1, true, "", resolver.NetworkStateUnknown, nil},
		{"out of range", 257, true, "", resolver.NetworkStateUnknown, nil},
		{"DNS only", 1, false, repeatedDNS, resolver.NetworkStateAvailable, cleanDNS},
		{"clear DNS only", 1, false, "", resolver.NetworkStateAvailable, nil},
	} {
		t.Run(test.name, func(t *testing.T) {
			var calls int
			checkDNS := func(addrs []string) {
				calls++
				if !reflect.DeepEqual(addrs, test.wantDNS) {
					t.Errorf("DNS = %v, want %v", addrs, test.wantDNS)
				}
			}
			NotifyNetworkChanged(test.state, test.generationChanged, test.dns,
				func(state resolver.NetworkState, addrs []string) {
					if !test.generationChanged || state != test.wantState {
						t.Errorf("unexpected network generation update with state %v", state)
					}
					checkDNS(addrs)
				}, func(addrs []string) {
					if test.generationChanged {
						t.Error("DNS-only update used for a network generation change")
					}
					checkDNS(addrs)
				})
			if calls != 1 {
				t.Errorf("got %d updates, want 1", calls)
			}
		})
	}
}
