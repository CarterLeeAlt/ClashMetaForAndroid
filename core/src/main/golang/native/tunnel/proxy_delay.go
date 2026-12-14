package tunnel

import (
	"context"
	"errors"
	"fmt"
	"net"
	"sync"
	"time"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
)

const (
	proxyDelayTimeout     = 5 * time.Second
	proxyDelayConcurrency = 10
	delayUntested         = "Untested"
	delaySuccess          = "Success"
	delayFailure          = "Failure"
	delayTimeout          = "Timeout"
	delayNotApplicable    = "NotApplicable"
)

type ProxyDelayResult struct {
	Name           string  `json:"name"`
	URL            string  `json:"url"`
	Delay          int     `json:"delay"`
	DurationMillis int64   `json:"durationMillis"`
	Status         string  `json:"status"`
	Error          *string `json:"error"`
}

type ProxyDelayCompletion struct {
	Status string  `json:"status"`
	Error  *string `json:"error"`
}

func CompleteProxyDelayTest(err error) ProxyDelayCompletion {
	if err == nil {
		return ProxyDelayCompletion{Status: "Completed"}
	}
	if errors.Is(err, context.Canceled) {
		return ProxyDelayCompletion{Status: "Cancelled"}
	}
	message := err.Error()
	return ProxyDelayCompletion{Status: "Failed", Error: &message}
}

type proxyDelaySnapshot struct {
	result      ProxyDelayResult
	completedAt time.Time
}

type proxyDelayBinding struct {
	target C.Proxy
	chain  []string
}

var proxyDelayTests = struct {
	sync.Mutex
	jobs    map[int64]context.CancelFunc
	results map[C.Proxy]proxyDelaySnapshot
	slots   chan struct{}
}{
	jobs:    make(map[int64]context.CancelFunc),
	results: make(map[C.Proxy]proxyDelaySnapshot),
	slots:   make(chan struct{}, proxyDelayConcurrency),
}

func StartProxyDelayTest(id int64) context.Context {
	ctx, cancel := context.WithCancel(context.Background())
	proxyDelayTests.Lock()
	proxyDelayTests.jobs[id] = cancel
	proxyDelayTests.Unlock()
	return ctx
}

func CancelProxyDelayTest(id int64) {
	proxyDelayTests.Lock()
	defer proxyDelayTests.Unlock()
	if cancel, ok := proxyDelayTests.jobs[id]; ok {
		cancel()
	}
}

func FinishProxyDelayTest(id int64) {
	proxyDelayTests.Lock()
	defer proxyDelayTests.Unlock()
	proxyDelayTests.jobs[id]()
	delete(proxyDelayTests.jobs, id)
}

func ResetProxyDelayTests() {
	proxyDelayTests.Lock()
	defer proxyDelayTests.Unlock()
	for _, cancel := range proxyDelayTests.jobs {
		cancel()
	}
	proxyDelayTests.results = make(map[C.Proxy]proxyDelaySnapshot)
}

func TestProxyGroup(ctx context.Context, name string, report func(ProxyDelayResult) bool) error {
	p := tunnel.Proxies()[name]
	if p == nil {
		return fmt.Errorf("proxy group %q not found", name)
	}
	group, ok := p.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		return fmt.Errorf("proxy %q is not a group", name)
	}
	return runProxyDelayTests(ctx, group.Proxies(), proxyDelayTimeout, report)
}

func runProxyDelayTests(parent context.Context, proxies []C.Proxy, timeout time.Duration, report func(ProxyDelayResult) bool) error {
	targets := make([]C.Proxy, 0, len(proxies))
	seen := make(map[C.Proxy]struct{})
	bindings := make(map[C.Proxy]proxyDelayBinding)
	for _, proxy := range proxies {
		target := resolveProxyDelayTarget(proxy, bindings).target
		if target == nil {
			return fmt.Errorf("proxy %q has no valid delay target", proxy.Name())
		}
		if _, exists := seen[target]; !exists {
			seen[target] = struct{}{}
			targets = append(targets, target)
		}
	}
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	results := make(chan struct {
		proxy  C.Proxy
		result ProxyDelayResult
	})
	go func() {
		var workers sync.WaitGroup
		limit := proxyDelayTests.slots
	schedule:
		for _, proxy := range targets {
			select {
			case limit <- struct{}{}:
			case <-ctx.Done():
				break schedule
			}
			if ctx.Err() != nil {
				<-limit
				break
			}
			workers.Add(1)
			go func(p C.Proxy) {
				defer workers.Done()
				defer func() { <-limit }()
				result := testProxyDelay(ctx, p, timeout)
				select {
				case results <- struct {
					proxy  C.Proxy
					result ProxyDelayResult
				}{p, result}:
				case <-ctx.Done():
				}
			}(proxy)
		}
		workers.Wait()
		close(results)
	}()
	for completed := range results {
		proxyDelayTests.Lock()
		active := ctx.Err() == nil
		if active {
			proxyDelayTests.results[completed.proxy] = proxyDelaySnapshot{completed.result, time.Now()}
		}
		proxyDelayTests.Unlock()
		if active && !report(completed.result) {
			cancel()
		}
	}
	return ctx.Err()
}

func testProxyDelay(parent context.Context, proxy C.Proxy, timeout time.Duration) ProxyDelayResult {
	if proxy.Type() == C.Reject || proxy.Type() == C.RejectDrop {
		return ProxyDelayResult{Name: proxy.Name(), URL: C.DefaultTestURL, Status: delayNotApplicable}
	}
	started := time.Now()
	ctx, cancel := context.WithTimeout(parent, timeout)
	defer cancel()
	var delay uint16
	var err error
	if prober, ok := proxy.(C.URLProber); ok {
		probeCtx, stop := resolver.CurrentNetwork().Bind(ctx)
		defer stop()
		delay, err = prober.ProbeURL(probeCtx, C.DefaultTestURL, nil)
	} else {
		err = errors.New("proxy does not support manual delay probes")
	}
	result := ProxyDelayResult{
		Name:           proxy.Name(),
		URL:            C.DefaultTestURL,
		Delay:          int(delay),
		DurationMillis: time.Since(started).Milliseconds(),
		Status:         delaySuccess,
	}
	if err == nil && ctx.Err() != nil {
		err = ctx.Err()
	}
	if err == nil && delay == 0 {
		err = errors.New("delay test returned no valid delay")
	}
	if err != nil {
		result.Delay = 0
		result.Status = delayFailure
		var timeoutError net.Error
		if errors.Is(ctx.Err(), context.DeadlineExceeded) || errors.Is(err, context.DeadlineExceeded) || errors.As(err, &timeoutError) && timeoutError.Timeout() {
			result.Status = delayTimeout
		}
		message := err.Error()
		result.Error = &message
		if parent.Err() == nil {
			log.Warnln("[APP] Delay test proxy=%q url=%s status=%s duration=%dms error=%q", result.Name, result.URL, result.Status, result.DurationMillis, message)
		}
	} else {
		log.Debugln("[APP] Delay test proxy=%q url=%s status=%s duration=%dms delay=%dms", result.Name, result.URL, result.Status, result.DurationMillis, result.Delay)
	}
	return result
}

func queryProxyDelay(proxy C.Proxy) (int, string) {
	target, _ := proxyDelayTarget(proxy)
	return queryProxyDelayTarget(target)
}

func queryProxyDelayTarget(proxy C.Proxy) (int, string) {
	if proxy == nil {
		return 0, delayUntested
	}
	proxyDelayTests.Lock()
	snapshot, ok := proxyDelayTests.results[proxy]
	proxyDelayTests.Unlock()
	if proxy.Type() == C.Reject || proxy.Type() == C.RejectDrop {
		if ok && snapshot.result.Status == delayNotApplicable {
			return 0, delayNotApplicable
		}
		return 0, delayUntested
	}
	history := proxy.ExtraDelayHistories()[C.DefaultTestURL].History
	if ok && snapshot.result.Status != delayNotApplicable && (len(history) == 0 || !history[len(history)-1].Time.After(snapshot.completedAt)) {
		return snapshot.result.Delay, snapshot.result.Status
	}
	if len(history) == 0 {
		return 0, delayUntested
	}
	if delay := history[len(history)-1].Delay; delay > 0 {
		return int(delay), delaySuccess
	}
	return 0, delayFailure
}

func proxyDelayTarget(proxy C.Proxy) (C.Proxy, []string) {
	binding := resolveProxyDelayTarget(proxy, make(map[C.Proxy]proxyDelayBinding))
	return binding.target, binding.chain
}

func resolveProxyDelayTarget(proxy C.Proxy, bindings map[C.Proxy]proxyDelayBinding) proxyDelayBinding {
	if proxy == nil {
		return proxyDelayBinding{chain: []string{}}
	}
	if binding, exists := bindings[proxy]; exists {
		return binding
	}
	// An unresolved entry also terminates cyclic selections.
	bindings[proxy] = proxyDelayBinding{chain: []string{}}
	binding := proxyDelayBinding{target: proxy, chain: []string{proxy.Name()}}
	switch proxy.Type() {
	case C.Selector, C.URLTest, C.Fallback:
		selected := resolveProxyDelayTarget(proxy.Unwrap(nil, false), bindings)
		if selected.target == nil {
			return bindings[proxy]
		}
		binding.target = selected.target
		binding.chain = append(binding.chain, selected.chain...)
	}
	bindings[proxy] = binding
	return binding
}
