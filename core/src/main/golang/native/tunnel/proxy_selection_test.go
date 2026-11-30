package tunnel

import (
	"errors"
	"io"
	"net"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/adapter/outbound"
	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/adapter/provider"
	C "github.com/metacubex/mihomo/constant"
	P "github.com/metacubex/mihomo/constant/provider"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

func selectionTestGroup(t *testing.T) *outboundgroup.Selector {
	t.Helper()
	proxies := []C.Proxy{
		adapter.NewProxy(outbound.NewDirectWithOption(outbound.DirectOption{Name: "first"})),
		adapter.NewProxy(outbound.NewDirectWithOption(outbound.DirectOption{Name: "second"})),
		adapter.NewProxy(outbound.NewDirectWithOption(outbound.DirectOption{Name: "third"})),
	}
	pd, err := provider.NewCompatibleProvider(t.Name(), proxies, provider.NewHealthCheck(proxies, "", 0, 0, true, nil))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = pd.Close() })
	group, err := outboundgroup.NewSelector(outboundgroup.GroupCommonOption{Name: t.Name()},
		outboundgroup.SelectorOption{DefaultSelected: "first"}, proxies[0], []P.ProxyProvider{pd})
	if err != nil {
		t.Fatal(err)
	}
	all := tunnel.Proxies()
	previous, existed := all[group.Name()]
	all[group.Name()] = adapter.NewProxy(group)
	t.Cleanup(func() {
		if existed {
			all[group.Name()] = previous
		} else {
			delete(all, group.Name())
		}
	})
	return group
}

type selectionTestConnections struct {
	tcp, peer net.Conn
	udp       net.PacketConn
	tcpID     string
	udpID     string
}

func openSelectionTestConnections(t *testing.T, chain outbound.ProxyAdapter) selectionTestConnections {
	t.Helper()
	tcp, peer := net.Pipe()
	udp, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		_ = tcp.Close()
		_ = peer.Close()
		t.Fatal(err)
	}
	tcpTracker := statistic.NewTCPTracker(outbound.NewConn(tcp, chain), statistic.DefaultManager, &C.Metadata{}, nil, 0, 0, true)
	udpTracker := statistic.NewUDPTracker(outbound.NewPacketConn(udp, chain), statistic.DefaultManager, &C.Metadata{}, nil, 0, 0, true)
	t.Cleanup(func() {
		_ = tcpTracker.Close()
		_ = peer.Close()
		_ = udpTracker.Close()
	})
	return selectionTestConnections{tcp: tcp, peer: peer, udp: udp, tcpID: tcpTracker.ID(), udpID: udpTracker.ID()}
}

func (c selectionTestConnections) assertClosed(t *testing.T) {
	t.Helper()
	if statistic.DefaultManager.Get(c.tcpID) != nil || statistic.DefaultManager.Get(c.udpID) != nil {
		t.Fatal("old TCP or UDP session remains registered")
	}
	_ = c.peer.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := c.peer.Read(make([]byte, 1)); !errors.Is(err, io.EOF) {
		t.Fatalf("TCP peer was not disconnected: %v", err)
	}
	if _, err := c.udp.WriteTo([]byte("probe"), c.udp.LocalAddr()); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("UDP socket was not closed: %v", err)
	}
}

func (c selectionTestConnections) assertOpen(t *testing.T) {
	t.Helper()
	if statistic.DefaultManager.Get(c.tcpID) == nil || statistic.DefaultManager.Get(c.udpID) == nil {
		t.Fatal("a non-switch operation removed an active session")
	}
	if err := c.tcp.SetReadDeadline(time.Time{}); err != nil {
		t.Fatalf("TCP socket was closed: %v", err)
	}
	if _, err := c.udp.WriteTo([]byte("probe"), c.udp.LocalAddr()); err != nil {
		t.Fatalf("UDP socket was closed: %v", err)
	}
}

func TestManualSelectionClosesAllTCPAndUDP(t *testing.T) {
	group := selectionTestGroup(t)
	selected := openSelectionTestConnections(t, group)
	unrelated := openSelectionTestConnections(t, outbound.NewDirect())
	if !PatchSelector(group.Name(), "second", true) || group.Now() != "second" {
		t.Fatal("new selection was not applied")
	}
	selected.assertClosed(t)
	unrelated.assertClosed(t)
	// Sessions opened after the switch remain usable until another actual switch.
	openSelectionTestConnections(t, group).assertOpen(t)
}

func TestUnchangedAndFailedSelectionsKeepConnections(t *testing.T) {
	for _, target := range []string{"first", "missing"} {
		t.Run(target, func(t *testing.T) {
			group := selectionTestGroup(t)
			connections := openSelectionTestConnections(t, group)
			if success := PatchSelector(group.Name(), target, true); success != (target == "first") {
				t.Fatalf("incorrect selection result for %s: %v", target, success)
			}
			if group.Now() != "first" {
				t.Fatal("failed selection changed the selected node")
			}
			connections.assertOpen(t)
		})
	}
	t.Run("missing group", func(t *testing.T) {
		connections := openSelectionTestConnections(t, outbound.NewDirect())
		if PatchSelector(t.Name(), "second", true) {
			t.Fatal("missing group reported success")
		}
		connections.assertOpen(t)
	})
}

func TestRestoredAndStoppedSelectionsKeepConnections(t *testing.T) {
	group := selectionTestGroup(t)
	connections := openSelectionTestConnections(t, group)
	if !PatchSelector(group.Name(), "second", false) || group.Now() != "second" {
		t.Fatal("saved selection was not restored")
	}
	connections.assertOpen(t)
	if !PatchSelector(group.Name(), "third", true) {
		t.Fatal("manual selection failed after restoring the saved selection")
	}
	connections.assertClosed(t)
}

func TestRapidManualSelectionsApplyInOrder(t *testing.T) {
	group := selectionTestGroup(t)
	for _, name := range []string{"second", "third", "first", "third"} {
		connections := openSelectionTestConnections(t, group)
		if !PatchSelector(group.Name(), name, true) || group.Now() != name {
			t.Fatalf("selection did not advance to %s", name)
		}
		connections.assertClosed(t)
	}
	connections := openSelectionTestConnections(t, group)
	if !PatchSelector(group.Name(), "third", true) {
		t.Fatal("repeated current selection reported failure")
	}
	connections.assertOpen(t)
}
