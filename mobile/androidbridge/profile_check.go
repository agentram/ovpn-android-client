package androidbridge

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"net"
	"net/http"
	"runtime"
	"slices"
	"strconv"
	"sync"
	"time"

	applog "github.com/xtls/xray-core/app/log"
	xlog "github.com/xtls/xray-core/common/log"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/core"
)

// The same pages that the app opens to check a connected VPN.
var checkPages = []string{"https://www.gstatic.com/generate_204", "https://cp.cloudflare.com/generate_204"}

// One check at a time: each starts an engine of its own.
var profileCheckMu sync.Mutex

// ProfileCheck opens a test page through one profile, without a TUN and without a local
// port. It does not change a running VPN: the two engines share no sockets.
type ProfileCheck struct {
	link      string
	ip        net.IP
	protector SocketProtector
	pages     []string
	trust     *x509.CertPool // Only for tests; nil means the authorities of the system.
	ctx       context.Context
	cancel    context.CancelFunc
}

// NewProfileCheck prepares a check of link at the resolved address of its server.
func NewProfileCheck(link, endpointIP string, protector SocketProtector) *ProfileCheck {
	ctx, cancel := context.WithCancel(context.Background())
	return &ProfileCheck{link: link, ip: net.ParseIP(endpointIP), protector: protector, pages: checkPages, ctx: ctx, cancel: cancel}
}

// Cancel ends the check, also one that has not started yet. Run returns soon after.
func (c *ProfileCheck) Cancel() { c.cancel() }

// Run returns the delay in milliseconds, or a stable code of the problem.
func (c *ProfileCheck) Run(timeoutMs int64) string {
	defer c.cancel()
	profileCheckMu.Lock()
	defer profileCheckMu.Unlock()
	ctx, cancel := context.WithTimeout(c.ctx, time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()
	started := time.Now()
	delay, issue := c.run(ctx)
	if c.ctx.Err() != nil {
		return "canceled"
	}
	engineDiag.profileChecked(c.link, issue, time.Since(started), c.ip)
	if issue != "" {
		return issue
	}
	return strconv.FormatInt(max(delay.Milliseconds(), 1), 10)
}

func (c *ProfileCheck) run(ctx context.Context) (time.Duration, string) {
	item, cfg := parseLink(c.link)
	if item.Issue != "" || c.ip == nil || c.protector == nil {
		return 0, "invalid_profile"
	}
	port := configureRuntimeOutbound(cfg, c.ip, runtime.GOOS == "android")
	config, err := buildEngineConfig(cfg, "")
	if err != nil {
		return 0, "engine_config"
	}
	// An engine with a log section takes over the log of the whole process, also of a running
	// VPN. This one has none: its messages go to the redacted log of the app from the start.
	config.App = slices.DeleteFunc(config.App, func(app *serial.TypedMessage) bool {
		return app.Type == serial.GetMessageType(&applog.Config{})
	})
	engineDiag.hide(newRedactor(c.link, c.ip.String()))
	xlog.RegisterHandler(engineDiag)
	instance, err := core.New(config)
	if err != nil {
		return 0, "engine_start"
	}
	defer instance.Close()
	diag := newDiagnostics(time.Now)
	diag.beginSession(c.link, c.ip)
	observeOutbound(instance, diag)
	dialer.allow(instance, &dialTarget{address: serverAddress(item, c.ip, port), protector: c.protector, ctx: ctx, diag: diag})
	defer dialer.forget(instance)
	if err := instance.Start(); err != nil {
		return 0, "engine_start"
	}
	transport := &http.Transport{
		TLSClientConfig:   &tls.Config{RootCAs: c.trust},
		ForceAttemptHTTP2: true,
		DialContext: func(_ context.Context, _, address string) (net.Conn, error) {
			dest, err := xnet.ParseDestination("tcp:" + address)
			if err != nil {
				return nil, err
			}
			return core.Dial(ctx, instance, dest)
		},
	}
	defer transport.CloseIdleConnections()
	if delay, ok := measure(ctx, transport, c.pages); ok {
		return delay, ""
	}
	return 0, diag.checkIssue()
}

// measure opens the pages at the same time, as the check of the VPN does, and takes the first
// that works. The second request on its connection gives the delay without the handshakes.
// It returns when all requests have ended.
func measure(ctx context.Context, transport http.RoundTripper, pages []string) (time.Duration, bool) {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	results := make(chan time.Duration, len(pages))
	for _, page := range pages {
		go func() {
			var delay time.Duration
			for range 2 {
				started := time.Now()
				if openPage(ctx, transport, page) != nil {
					results <- 0
					return
				}
				delay = time.Since(started)
			}
			results <- delay
		}()
	}
	var first time.Duration
	for range pages {
		if delay := <-results; delay > 0 && first == 0 {
			first = delay
			cancel()
		}
	}
	return first, first > 0
}

func openPage(ctx context.Context, transport http.RoundTripper, page string) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, page, nil)
	if err != nil {
		return err
	}
	req.Header.Set("Cache-Control", "no-store")
	res, err := transport.RoundTrip(req)
	if err != nil {
		return err
	}
	_ = res.Body.Close()
	if res.StatusCode != http.StatusNoContent {
		return errors.New("unexpected answer")
	}
	return nil
}
