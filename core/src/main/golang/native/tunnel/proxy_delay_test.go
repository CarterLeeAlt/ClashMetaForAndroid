package tunnel

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/adapter/outbound"
	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/adapter/provider"
	"github.com/metacubex/mihomo/common/utils"
	"github.com/metacubex/mihomo/component/ca"
	C "github.com/metacubex/mihomo/constant"
	P "github.com/metacubex/mihomo/constant/provider"
	"github.com/metacubex/mihomo/tunnel"
)

type delayTestProxy struct {
	C.Proxy
	name      string
	proxyType C.AdapterType
	selected  C.Proxy
	test      func(context.Context, string) (uint16, error)
	histories map[string][]C.DelayHistory
	calls     atomic.Int32
}

type outboundErrorDialer struct {
	C.Dialer
	err error
}

type manualProbeAdapter struct {
	C.ProxyAdapter
	dial func(context.Context, *C.Metadata) (C.Conn, error)
}

func (a *manualProbeAdapter) DialContext(ctx context.Context, metadata *C.Metadata) (C.Conn, error) {
	return a.dial(ctx, metadata)
}

func TestManualProxyDelayLeavesHealthUnchanged(t *testing.T) {
	ResetProxyDelayTests()
	t.Cleanup(ResetProxyDelayTests)
	targetURL, err := url.Parse(C.DefaultTestURL)
	if err != nil {
		t.Fatal(err)
	}
	server := startManualProbeServer(t, targetURL)
	outboundAdapter := &manualProbeAdapter{
		ProxyAdapter: outbound.NewDirectWithOption(outbound.DirectOption{Name: "manual-probe"}),
	}
	proxy := adapter.NewProxy(outboundAdapter)
	t.Cleanup(func() { _ = proxy.Close() })
	dialServer := func(ctx context.Context, metadata *C.Metadata) (C.Conn, error) {
		if metadata.Host != targetURL.Hostname() {
			t.Errorf("unexpected probe host %q", metadata.Host)
		}
		conn, err := new(net.Dialer).DialContext(ctx, "tcp", server.Listener.Addr().String())
		if err != nil {
			return nil, err
		}
		return outbound.NewConn(conn, outboundAdapter), nil
	}
	dialFailure := errors.New("test dial failure")
	failDial := func(context.Context, *C.Metadata) (C.Conn, error) { return nil, dialFailure }

	for _, test := range []struct {
		name   string
		status string
		alive  bool
	}{
		{"success", delaySuccess, false},
		{"failure", delayFailure, true},
		{"cancelled in flight", "", true},
	} {
		t.Run(test.name, func(t *testing.T) {
			outboundAdapter.dial = failDial
			if test.alive {
				outboundAdapter.dial = dialServer
			}
			if _, err := proxy.URLTest(context.Background(), C.DefaultTestURL, nil); (err == nil) != test.alive {
				t.Fatalf("could not seed health state: %v", err)
			}
			history, extra := proxy.DelayHistory(), proxy.ExtraDelayHistories()
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			switch test.status {
			case delaySuccess:
				outboundAdapter.dial = dialServer
			case delayFailure:
				outboundAdapter.dial = failDial
			default:
				outboundAdapter.dial = func(ctx context.Context, _ *C.Metadata) (C.Conn, error) {
					cancel()
					<-ctx.Done()
					return nil, ctx.Err()
				}
			}
			previousDelay, previousStatus := queryProxyDelay(proxy)
			var results []ProxyDelayResult
			err := runProxyDelayTests(ctx, []C.Proxy{proxy}, 3*time.Second, func(result ProxyDelayResult) bool {
				results = append(results, result)
				return true
			})
			delay, status := queryProxyDelay(proxy)
			if test.status == "" {
				if !errors.Is(err, context.Canceled) || len(results) != 0 || delay != previousDelay || status != previousStatus {
					t.Fatalf("cancelled probe changed UI results: err=%v reports=%+v snapshot=%d %s", err, results, delay, status)
				}
			} else if err != nil || len(results) != 1 || results[0].URL != C.DefaultTestURL ||
				status != test.status || results[0].Status != status || results[0].Delay != delay ||
				(delay > 0) != (status == delaySuccess) {
				t.Fatalf("unexpected UI results: err=%v reports=%+v snapshot=%d %s", err, results, delay, status)
			}

			// Proxy exposes its overall health through JSON and its per-URL health through the proxy interface.
			var health struct{ Alive *bool }
			data, err := proxy.MarshalJSON()
			if err != nil {
				t.Fatal(err)
			}
			if err := json.Unmarshal(data, &health); err != nil {
				t.Fatal(err)
			}
			if health.Alive == nil || *health.Alive != test.alive || proxy.AliveForTestUrl(C.DefaultTestURL) != test.alive ||
				!reflect.DeepEqual(proxy.DelayHistory(), history) || !reflect.DeepEqual(proxy.ExtraDelayHistories(), extra) {
				t.Fatal("manual delay test changed proxy health or delay history")
			}
		})
	}
}

func startManualProbeServer(t *testing.T, targetURL *url.URL) *httptest.Server {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	certificate := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		DNSNames:     []string{targetURL.Hostname()},
		NotBefore:    now.Add(-time.Hour),
		NotAfter:     now.Add(time.Hour),
	}
	der, err := x509.CreateCertificate(rand.Reader, certificate, certificate, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	if err := ca.AddCertificate(string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}))); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(ca.ResetCertificate)
	server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodHead || r.URL.Path != targetURL.Path {
			t.Errorf("unexpected request %s %s", r.Method, r.URL.Path)
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	server.TLS = &tls.Config{Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: key}}}
	server.StartTLS()
	t.Cleanup(server.Close)
	return server
}

func (d outboundErrorDialer) DialContext(context.Context, string, string) (net.Conn, error) {
	return nil, d.err
}

func TestProxyDelayRetainsOutboundTimeoutType(t *testing.T) {
	for _, kind := range []string{"vless", "vmess", "trojan"} {
		t.Run(kind, func(t *testing.T) {
			for _, timeout := range []bool{true, false} {
				original := error(&net.OpError{Op: "dial", Net: "tcp", Err: os.ErrDeadlineExceeded})
				want := delayTimeout
				if !timeout {
					original = errors.New("connection refused")
					want = delayFailure
				}
				proxy, err := adapter.ParseProxy(map[string]any{
					"name": kind, "type": kind, "server": "test.invalid", "port": 443,
					"uuid": "00000000-0000-0000-0000-000000000000", "cipher": "auto", "alterId": 0, "password": "test",
				}, adapter.WithDialerForAPI(outboundErrorDialer{err: original}))
				if err != nil {
					t.Fatal(err)
				}
				result := testProxyDelay(context.Background(), proxy, time.Second)
				_ = proxy.Close()
				if result.Status != want || result.Error == nil || !strings.Contains(*result.Error, original.Error()) {
					t.Fatalf("outbound lost the original error type: timeout=%t want=%s result=%+v", timeout, want, result)
				}
			}
		})
	}
}

func TestProxyDelayCompletionDistinguishesCancellationAndFailure(t *testing.T) {
	for _, test := range []struct {
		name   string
		err    error
		status string
	}{
		{"completed", nil, "Completed"},
		{"cancelled", context.Canceled, "Cancelled"},
		{"wrapped cancellation", fmt.Errorf("probe: %w", context.Canceled), "Cancelled"},
		{"same text is not cancellation", errors.New("context canceled"), "Failed"},
		{"real failure", errors.New("group not found"), "Failed"},
	} {
		t.Run(test.name, func(t *testing.T) {
			result := CompleteProxyDelayTest(test.err)
			if result.Status != test.status {
				t.Fatalf("got %+v, want %s", result, test.status)
			}
			if test.status == "Failed" {
				if result.Error == nil || *result.Error != test.err.Error() {
					t.Fatalf("lost failure detail: %+v", result)
				}
			} else if result.Error != nil {
				t.Fatalf("normal completion carries an error: %+v", result)
			}
		})
	}
}

type changingDelayHistoryProxy struct {
	C.Proxy
	reads atomic.Int32
}

type changingDelaySelectionProxy struct {
	C.Proxy
	choices []C.Proxy
	reads   atomic.Int32
}

func (p *changingDelaySelectionProxy) Unwrap(_ *C.Metadata, touch bool) C.Proxy {
	if touch {
		panic("snapshot must not touch a provider")
	}
	return p.choices[int(p.reads.Add(1)-1)%len(p.choices)]
}

func (p *changingDelayHistoryProxy) ExtraDelayHistories() map[string]C.ProxyState {
	return map[string]C.ProxyState{C.DefaultTestURL: {History: []C.DelayHistory{{Time: time.Now(), Delay: uint16(111 + p.reads.Add(1))}}}}
}

func TestProxyDelaySnapshotReadsEachTargetOnce(t *testing.T) {
	ResetProxyDelayTests()
	t.Cleanup(ResetProxyDelayTests)
	node := &changingDelayHistoryProxy{Proxy: adapter.NewProxy(outbound.NewDirectWithOption(outbound.DirectOption{Name: "AWJP-TCP-Reality"}))}
	proxies := []C.Proxy{node}
	pd, err := provider.NewCompatibleProvider(t.Name(), proxies, provider.NewHealthCheck(proxies, "", 0, 0, true, nil))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = pd.Close() })
	group, err := outboundgroup.NewSelector(outboundgroup.GroupCommonOption{Name: "Node Selection"},
		outboundgroup.SelectorOption{DefaultSelected: node.Name()}, node, []P.ProxyProvider{pd})
	if err != nil {
		t.Fatal(err)
	}
	for _, order := range [][]C.Proxy{{adapter.NewProxy(group), node}, {node, adapter.NewProxy(group)}} {
		node.reads.Store(0)
		converted := convertProxies(order, nil, make(map[C.Proxy]proxyDelayBinding))
		if node.reads.Load() != 1 || converted[0].Delay != converted[1].Delay || converted[0].DelayStatus != converted[1].DelayStatus {
			t.Fatalf("one snapshot read the same AWJP target more than once: reads=%d delays=%d/%d", node.reads.Load(), converted[0].Delay, converted[1].Delay)
		}
	}
	t.Run("parent and nested cards share one selection snapshot", func(t *testing.T) {
		other := adapter.NewProxy(outbound.NewDirectWithOption(outbound.DirectOption{Name: "other"}))
		selected := &changingDelaySelectionProxy{Proxy: adapter.NewProxy(group), choices: []C.Proxy{node, other}}
		children := []C.Proxy{selected, node}
		parentProvider, err := provider.NewCompatibleProvider(t.Name(), children, provider.NewHealthCheck(children, "", 0, 0, true, nil))
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = parentProvider.Close() })
		parent, err := outboundgroup.NewSelector(outboundgroup.GroupCommonOption{Name: t.Name()},
			outboundgroup.SelectorOption{DefaultSelected: selected.Name()}, selected, []P.ProxyProvider{parentProvider})
		if err != nil {
			t.Fatal(err)
		}
		all := tunnel.Proxies()
		previous, existed := all[parent.Name()]
		all[parent.Name()] = adapter.NewProxy(parent)
		t.Cleanup(func() {
			if existed {
				all[parent.Name()] = previous
			} else {
				delete(all, parent.Name())
			}
		})
		node.reads.Store(0)
		converted := QueryProxyGroup(parent.Name(), Default, nil)
		if converted.Now != selected.Name() || selected.reads.Load() != 1 || node.reads.Load() != 1 ||
			converted.Proxies[0].Delay != converted.Proxies[1].Delay || converted.Proxies[0].DelayChain[1] != node.Name() {
			t.Fatalf("parent query mixed selection snapshots: now=%s selectionReads=%d historyReads=%d proxies=%+v", converted.Now, selected.reads.Load(), node.reads.Load(), converted.Proxies)
		}
	})
}

func (p *delayTestProxy) Name() string { return p.name }

func (p *delayTestProxy) Type() C.AdapterType { return p.proxyType }

func (p *delayTestProxy) Unwrap(_ *C.Metadata, touch bool) C.Proxy {
	if touch {
		panic("delay applicability check must not touch a provider")
	}
	return p.selected
}

func (p *delayTestProxy) ProbeURL(ctx context.Context, url string, _ utils.IntRanges[uint16]) (uint16, error) {
	p.calls.Add(1)
	return p.test(ctx, url)
}

func (p *delayTestProxy) ExtraDelayHistories() map[string]C.ProxyState {
	states := make(map[string]C.ProxyState, len(p.histories))
	for url, history := range p.histories {
		states[url] = C.ProxyState{History: history}
	}
	return states
}

func TestProxyDelayStreamsBeforeGroupCompletes(t *testing.T) {
	ResetProxyDelayTests()
	t.Cleanup(ResetProxyDelayTests)
	releaseSlow := make(chan struct{})
	slow := &delayTestProxy{name: "slow", test: func(ctx context.Context, url string) (uint16, error) {
		select {
		case <-releaseSlow:
			return 120, nil
		case <-ctx.Done():
			return 0, ctx.Err()
		}
	}}
	fast := &delayTestProxy{name: "fast", test: func(_ context.Context, url string) (uint16, error) {
		if url != "https://www.youtube.com/generate_204" {
			t.Errorf("unexpected URL: %s", url)
		}
		return 35, nil
	}}
	updates := make(chan ProxyDelayResult, 2)
	done := make(chan error, 1)
	go func() {
		done <- runProxyDelayTests(context.Background(), []C.Proxy{slow, fast}, time.Second, func(result ProxyDelayResult) bool {
			updates <- result
			return true
		})
	}()
	select {
	case result := <-updates:
		if result.Name != "fast" || result.Status != delaySuccess || result.Delay != 35 {
			t.Fatalf("unexpected first result: %+v", result)
		}
	case <-time.After(time.Second):
		t.Fatal("fast result waited for the slow node")
	}
	select {
	case <-done:
		t.Fatal("group completed before the slow node was released")
	default:
	}
	close(releaseSlow)
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if result := <-updates; result.Name != "slow" || result.Delay != 120 {
		t.Fatalf("unexpected last result: %+v", result)
	}
	if fast.calls.Load() != 1 || slow.calls.Load() != 1 {
		t.Fatal("a node was tested more than once")
	}
}

func TestProxyDelayPreservesFailureAndTimeout(t *testing.T) {
	ResetProxyDelayTests()
	t.Cleanup(ResetProxyDelayTests)
	original := errors.New("new handshake needed")
	failed := &delayTestProxy{name: "failed", test: func(context.Context, string) (uint16, error) { return 0, original }}
	timedOut := &delayTestProxy{name: "timeout", test: func(ctx context.Context, _ string) (uint16, error) {
		<-ctx.Done()
		return 0, ctx.Err()
	}}
	results := make(map[string]ProxyDelayResult)
	err := runProxyDelayTests(context.Background(), []C.Proxy{failed, timedOut}, 20*time.Millisecond, func(result ProxyDelayResult) bool {
		results[result.Name] = result
		return true
	})
	if err != nil {
		t.Fatal(err)
	}
	if result := results["failed"]; result.Status != delayFailure || result.Error == nil || *result.Error != original.Error() {
		t.Fatalf("failure was lost: %+v", result)
	}
	if result := results["timeout"]; result.Status != delayTimeout || result.Error == nil || result.DurationMillis < 20 {
		t.Fatalf("timeout was lost: %+v", result)
	}
	if delay, status := queryProxyDelay(timedOut); delay != 0 || status != delayTimeout {
		t.Fatalf("timeout snapshot was lost: %d %s", delay, status)
	}
}

func TestProxyDelayConcurrencyLimit(t *testing.T) {
	ResetProxyDelayTests()
	t.Cleanup(ResetProxyDelayTests)
	var active, maximum atomic.Int32
	started := make(chan struct{}, 20)
	release := make(chan struct{})
	proxies := make([]C.Proxy, 20)
	for index := range proxies {
		proxies[index] = &delayTestProxy{name: fmt.Sprint(index), test: func(ctx context.Context, _ string) (uint16, error) {
			count := active.Add(1)
			defer active.Add(-1)
			for previous := maximum.Load(); count > previous && !maximum.CompareAndSwap(previous, count); previous = maximum.Load() {
			}
			started <- struct{}{}
			select {
			case <-release:
				return 10, nil
			case <-ctx.Done():
				return 0, ctx.Err()
			}
		}}
	}
	done := make(chan error, 2)
	for _, group := range [][]C.Proxy{proxies[:10], proxies[10:]} {
		go func(group []C.Proxy) {
			done <- runProxyDelayTests(context.Background(), group, time.Second, func(ProxyDelayResult) bool { return true })
		}(group)
	}
	for index := 0; index < proxyDelayConcurrency; index++ {
		select {
		case <-started:
		case <-time.After(time.Second):
			t.Fatal("workers did not reach the configured concurrency")
		}
	}
	select {
	case <-started:
		t.Fatal("more than ten nodes ran concurrently")
	default:
	}
	close(release)
	for index := 0; index < 2; index++ {
		if err := <-done; err != nil {
			t.Fatal(err)
		}
	}
	if maximum.Load() != proxyDelayConcurrency {
		t.Fatalf("maximum concurrency: %d", maximum.Load())
	}
}

func TestProxyDelayHistoryUsesOnlyConfiguredURL(t *testing.T) {
	ResetProxyDelayTests()
	t.Cleanup(ResetProxyDelayTests)
	proxy := &delayTestProxy{histories: map[string][]C.DelayHistory{
		C.DefaultTestURL:                       {{Time: time.Now(), Delay: 80}},
		"https://www.gstatic.com/generate_204": {{Time: time.Now(), Delay: 0}},
	}}
	for index := 0; index < 100; index++ {
		if delay, status := queryProxyDelay(proxy); delay != 80 || status != delaySuccess {
			t.Fatalf("wrong URL result: %d %s", delay, status)
		}
	}
	delete(proxy.histories, C.DefaultTestURL)
	if delay, status := queryProxyDelay(proxy); delay != 0 || status != delayUntested {
		t.Fatalf("untested node reported a failure: %d %s", delay, status)
	}
}

func TestProxyDelayResetCancelsStaleResults(t *testing.T) {
	ResetProxyDelayTests()
	t.Cleanup(ResetProxyDelayTests)
	ctx := StartProxyDelayTest(1)
	defer FinishProxyDelayTest(1)
	started := make(chan struct{})
	proxy := &delayTestProxy{name: "cancelled", test: func(ctx context.Context, _ string) (uint16, error) {
		close(started)
		<-ctx.Done()
		return 42, nil
	}}
	var reports atomic.Int32
	done := make(chan error, 1)
	go func() {
		done <- runProxyDelayTests(ctx, []C.Proxy{proxy}, time.Second, func(ProxyDelayResult) bool { reports.Add(1); return true })
	}()
	<-started
	ResetProxyDelayTests()
	if err := <-done; !errors.Is(err, context.Canceled) {
		t.Fatalf("unexpected reset result: %v", err)
	}
	if reports.Load() != 0 {
		t.Fatal("stale result reached the observer")
	}
	if _, status := queryProxyDelay(proxy); status != delayUntested {
		t.Fatalf("stale result was retained: %s", status)
	}
}

func TestProxyDelayObserverDisconnectStopsRemainingWork(t *testing.T) {
	ResetProxyDelayTests()
	t.Cleanup(ResetProxyDelayTests)
	ctx := StartProxyDelayTest(2)
	defer FinishProxyDelayTest(2)
	CancelProxyDelayTest(2)
	proxy := &delayTestProxy{name: "not started", test: func(context.Context, string) (uint16, error) {
		t.Error("cancelled test opened a connection")
		return 10, nil
	}}
	if err := runProxyDelayTests(ctx, []C.Proxy{proxy}, time.Second, func(ProxyDelayResult) bool {
		t.Error("cancelled test reported a result")
		return true
	}); !errors.Is(err, context.Canceled) {
		t.Fatalf("unexpected cancellation: %v", err)
	}
	proxy.test = func(context.Context, string) (uint16, error) { return 10, nil }
	var reports int
	err := runProxyDelayTests(context.Background(), []C.Proxy{proxy}, time.Second, func(ProxyDelayResult) bool {
		reports++
		return false
	})
	if !errors.Is(err, context.Canceled) || reports != 1 {
		t.Fatalf("disconnect result: err=%v reports=%d", err, reports)
	}
}

func TestProxyDelayRejectsAreNotApplicable(t *testing.T) {
	ResetProxyDelayTests()
	t.Cleanup(ResetProxyDelayTests)
	for _, proxyType := range []C.AdapterType{C.Reject, C.RejectDrop} {
		t.Run(proxyType.String(), func(t *testing.T) {
			// Use a custom name so applicability is determined by outbound type.
			reject := &delayTestProxy{name: "custom outbound", proxyType: proxyType,
				test: func(context.Context, string) (uint16, error) {
					t.Error("reject outbound received a network probe")
					return 0, errors.New("unexpected test")
				},
				histories: map[string][]C.DelayHistory{C.DefaultTestURL: {{Time: time.Now(), Delay: 0}}},
			}
			selector := &delayTestProxy{name: "selector", proxyType: C.Selector, selected: reject}
			nested := &delayTestProxy{name: "nested", proxyType: C.Selector, selected: selector}
			for _, proxy := range []*delayTestProxy{reject, selector, nested} {
				if delay, status := queryProxyDelay(proxy); delay != 0 || status != delayUntested {
					t.Fatalf("untested rejection must have no result: %d %s", delay, status)
				}
			}
			var reported []ProxyDelayResult
			err := runProxyDelayTests(context.Background(), []C.Proxy{reject, selector, nested}, time.Second, func(result ProxyDelayResult) bool {
				reported = append(reported, result)
				return true
			})
			if err != nil {
				t.Fatal(err)
			}
			if len(reported) != 1 || reported[0].Name != reject.name {
				t.Fatalf("reject and its groups must share one N/A result: %+v", reported)
			}
			for _, result := range reported {
				if result.Status != delayNotApplicable || result.Delay != 0 || result.Error != nil || result.DurationMillis != 0 {
					t.Fatalf("reject reported as a network result: %+v", result)
				}
			}
			for _, proxy := range []*delayTestProxy{reject, selector, nested} {
				if proxy.calls.Load() != 0 {
					t.Fatalf("outbound was tested: %s", proxy.name)
				}
				if delay, status := queryProxyDelay(proxy); delay != 0 || status != delayNotApplicable {
					t.Fatalf("N/A snapshot lost: %d %s", delay, status)
				}
			}
			ResetProxyDelayTests()
			for _, proxy := range []*delayTestProxy{reject, selector, nested} {
				if _, status := queryProxyDelay(proxy); status != delayUntested {
					t.Fatalf("rejection result survived a profile reset: %s", status)
				}
			}
		})
	}
}

func TestProxyDelaySelectorLeavesRejectedExit(t *testing.T) {
	ResetProxyDelayTests()
	t.Cleanup(ResetProxyDelayTests)
	reject := &delayTestProxy{name: "reject", proxyType: C.Reject}
	selector := &delayTestProxy{name: "selector", proxyType: C.Selector, selected: reject,
		test: func(context.Context, string) (uint16, error) { return 80, nil },
	}
	if err := runProxyDelayTests(context.Background(), []C.Proxy{selector}, time.Second, func(ProxyDelayResult) bool { return true }); err != nil {
		t.Fatal(err)
	}
	selector.selected = &delayTestProxy{name: "real node", proxyType: C.Vless,
		test: func(context.Context, string) (uint16, error) { return 80, nil },
	}
	if delay, status := queryProxyDelay(selector); delay != 0 || status != delayUntested {
		t.Fatalf("N/A remained after selecting a real exit: %d %s", delay, status)
	}
	if err := runProxyDelayTests(context.Background(), []C.Proxy{selector}, time.Second, func(ProxyDelayResult) bool { return true }); err != nil {
		t.Fatal(err)
	}
	if delay, status := queryProxyDelay(selector); status != delaySuccess || delay != 80 || selector.calls.Load() != 0 {
		t.Fatalf("real selected exit was not used: %d %s groupCalls=%d", delay, status, selector.calls.Load())
	}
}

func TestProxyDelayRejectNameDoesNotSkipARealNode(t *testing.T) {
	proxy := &delayTestProxy{name: "REJECT", proxyType: C.Vless,
		test: func(context.Context, string) (uint16, error) { return 123, nil },
	}
	result := testProxyDelay(context.Background(), proxy, time.Second)
	if result.Status != delaySuccess || result.Delay != 123 || proxy.calls.Load() != 1 {
		t.Fatalf("real node was classified by its display name: %+v", result)
	}
}

func TestProxyDelayGroupSharesSelectedNodeResult(t *testing.T) {
	ResetProxyDelayTests()
	t.Cleanup(ResetProxyDelayTests)
	node := &delayTestProxy{name: "node", proxyType: C.Vless,
		histories: map[string][]C.DelayHistory{C.DefaultTestURL: {{Time: time.Now(), Delay: 88}}},
		test:      func(context.Context, string) (uint16, error) { return 123, nil },
	}
	group := &delayTestProxy{name: "group", proxyType: C.Selector, selected: node,
		histories: map[string][]C.DelayHistory{C.DefaultTestURL: {{Time: time.Now(), Delay: 299}}},
		test: func(context.Context, string) (uint16, error) {
			t.Error("selected group must not be probed independently")
			return 299, nil
		},
	}
	if delay, status := queryProxyDelay(group); delay != 88 || status != delaySuccess {
		t.Fatalf("group used its own history instead of its selected node: %d %s", delay, status)
	}
	var reports []ProxyDelayResult
	if err := runProxyDelayTests(context.Background(), []C.Proxy{group, node}, time.Second, func(result ProxyDelayResult) bool {
		reports = append(reports, result)
		return true
	}); err != nil {
		t.Fatal(err)
	}
	if len(reports) != 1 || reports[0].Name != "node" || node.calls.Load() != 1 || group.calls.Load() != 0 {
		t.Fatalf("group and node did not share one test: results=%+v nodeCalls=%d groupCalls=%d", reports, node.calls.Load(), group.calls.Load())
	}
	if delay, status := queryProxyDelay(group); delay != 123 || status != delaySuccess {
		t.Fatalf("group did not adopt the selected node result: %d %s", delay, status)
	}
	group.selected = &delayTestProxy{name: "new node", proxyType: C.Vless}
	if delay, status := queryProxyDelay(group); delay != 0 || status != delayUntested {
		t.Fatalf("old node delay survived a selection change: %d %s", delay, status)
	}
	for _, kind := range []C.AdapterType{C.Selector, C.URLTest, C.Fallback} {
		t.Run(kind.String(), func(t *testing.T) {
			group.proxyType = kind
			group.selected = node
			nested := &delayTestProxy{name: "nested", proxyType: C.Selector, selected: group}
			target, chain := proxyDelayTarget(nested)
			if target != node || strings.Join(chain, "/") != "nested/group/node" {
				t.Fatalf("incorrect selected delay chain: %v", chain)
			}
			if delay, status := queryProxyDelay(nested); delay != 123 || status != delaySuccess {
				t.Fatalf("nested group did not use its terminal node: %d %s", delay, status)
			}
		})
	}
	t.Run("selection changes during test", func(t *testing.T) {
		started := make(chan struct{})
		release := make(chan struct{})
		old := &delayTestProxy{name: "old", proxyType: C.Vless, test: func(context.Context, string) (uint16, error) {
			close(started)
			<-release
			return 222, nil
		}}
		group.proxyType = C.Selector
		group.selected = old
		done := make(chan error, 1)
		var result ProxyDelayResult
		go func() {
			done <- runProxyDelayTests(context.Background(), []C.Proxy{group}, time.Second, func(value ProxyDelayResult) bool { result = value; return true })
		}()
		<-started
		group.selected = node
		close(release)
		if err := <-done; err != nil {
			t.Fatal(err)
		}
		if result.Name != "old" || result.Delay != 222 {
			t.Fatalf("old result was attributed to another node: %+v", result)
		}
		if delay, status := queryProxyDelay(group); delay != 123 || status != delaySuccess {
			t.Fatalf("late old-node result replaced current selection: %d %s", delay, status)
		}
	})
	t.Run("cycle has no target", func(t *testing.T) {
		group.selected = group
		if target, chain := proxyDelayTarget(group); target != nil || len(chain) != 0 {
			t.Fatalf("cyclic group resolved to a node: %v", chain)
		}
		if err := runProxyDelayTests(context.Background(), []C.Proxy{group}, time.Second, func(ProxyDelayResult) bool { t.Error("cycle produced a result"); return true }); err == nil {
			t.Fatal("cyclic group was tested")
		}
	})
	t.Run("load balance has no fixed selection", func(t *testing.T) {
		balanced := &delayTestProxy{name: "balanced", proxyType: C.LoadBalance, selected: node}
		if target, chain := proxyDelayTarget(balanced); target != balanced || strings.Join(chain, "/") != "balanced" {
			t.Fatalf("load balance was attributed to one member: %v", chain)
		}
	})
}
