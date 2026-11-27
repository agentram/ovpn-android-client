package androidbridge

import (
	"sync"
	"time"

	"github.com/xtls/xray-core/proxy/tun"
)

var tracing struct {
	sync.Mutex
	engine *traceTap
	last   *trafficTrace
}

func installTunnelTrace() (func(), func(traceDialOutcome, time.Duration)) {
	tap := new(traceTap)
	tracing.Lock()
	tracing.engine = tap
	tracing.Unlock()
	tun.SetAndroidTunObserver(&tun.AndroidTunObserver{Read: tap.read, Write: tap.write})
	return func() { tun.SetAndroidTunObserver(nil) }, tap.dial
}

func stopTunnelTrace() {
	tracing.Lock()
	defer tracing.Unlock()
	if tracing.engine != nil {
		if t := tracing.engine.session.Swap(nil); t != nil {
			t.stop()
		}
		tracing.engine = nil
	}
}

// StartTrafficTrace begins a fixed-duration, headers-only diagnostic session.
func StartTrafficTrace() bool {
	tracing.Lock()
	defer tracing.Unlock()
	if tracing.engine == nil || tracing.engine.session.Load() != nil {
		return false
	}
	t := newTrafficTrace(time.Now())
	tracing.last = t
	tracing.engine.session.Store(t)
	return true
}

// FinishTrafficTrace closes the last session and returns its bounded summary.
func FinishTrafficTrace() string {
	tracing.Lock()
	defer tracing.Unlock()
	t := tracing.last
	if t == nil {
		return ""
	}
	t.stop()
	if tracing.engine != nil {
		tracing.engine.session.CompareAndSwap(t, nil)
	}
	tracing.last = nil
	return t.summary()
}
