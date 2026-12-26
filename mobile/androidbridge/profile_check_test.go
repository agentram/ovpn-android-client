package androidbridge

import (
	"context"
	"crypto/x509"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	xlog "github.com/xtls/xray-core/common/log"
	"github.com/xtls/xray-core/core"

	"xraykeeper/internal/model"
	"xraykeeper/internal/xraycfg"
)

var allowSockets = protectFunc(func(int32) bool { return true })

func plainLink(port int) string {
	return xraycfg.BuildVLESSLink(xraycfg.LinkInput{Profile: model.TransportProfilePlainXHTTP,
		Address: "vpn.example.com", Port: port, UUID: xhttpTestID, Label: "Example"})
}

func TestProfileCheck(t *testing.T) {
	status := http.StatusNoContent
	site := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(status) }))
	defer site.Close()
	trust := x509.NewCertPool()
	trust.AddCert(site.Certificate())
	port := freePort(t)
	server := startServer(t, map[string]any{
		"listen": "127.0.0.1", "port": port, "protocol": "vless",
		"settings":       map[string]any{"decryption": "none", "clients": []any{map[string]string{"id": xhttpTestID}}},
		"streamSettings": map[string]any{"network": "xhttp", "security": "none", "xhttpSettings": map[string]any{"path": "/", "mode": "auto"}},
	})
	defer server.Close()
	run := func(link string, protector SocketProtector) string {
		check := NewProfileCheck(link, "127.0.0.1", protector)
		check.pages, check.trust = []string{site.URL}, trust
		return check.Run(5000)
	}

	if ms, err := strconv.Atoi(run(plainLink(port), allowSockets)); err != nil || ms < 1 {
		t.Fatalf("a working profile: %d, %v", ms, err)
	}
	if len(dialer.targets) != 0 {
		t.Fatal("the check keeps its access to the network")
	}
	status = http.StatusOK
	if got := run(plainLink(port), allowSockets); got != "probe_failed" {
		t.Errorf("a changed page: %s", got)
	}
	if got := run(plainLink(freePort(t)), allowSockets); got != "server_unreachable" {
		t.Errorf("a closed port: %s", got)
	}
	if got := run(plainLink(port), protectFunc(func(int32) bool { return false })); got != "socket_protection" {
		t.Errorf("a socket that is not protected: %s", got)
	}
	if got := run("vless://broken", allowSockets); got != "invalid_profile" {
		t.Errorf("a broken link: %s", got)
	}
	if report := engineDiag.snapshot(); !strings.Contains(report, "profile_check") || strings.Contains(report, xhttpTestID) {
		t.Error("the report has no result of the check or has its key")
	}
}

func TestProfileCheckEndsOnTimeAndOnCancel(t *testing.T) {
	release := make(chan struct{})
	silent := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { <-release }))
	defer silent.Close()
	defer close(release)
	port, _ := strconv.Atoi(silent.URL[strings.LastIndex(silent.URL, ":")+1:])

	started := time.Now()
	if got := NewProfileCheck(plainLink(port), "127.0.0.1", allowSockets).Run(300); got != "probe_failed" {
		t.Errorf("a silent server: %s", got)
	}
	check := NewProfileCheck(plainLink(port), "127.0.0.1", allowSockets)
	time.AfterFunc(200*time.Millisecond, check.Cancel)
	if got := check.Run(20000); got != "canceled" {
		t.Errorf("a canceled check: %s", got)
	}
	early := NewProfileCheck(plainLink(port), "127.0.0.1", allowSockets)
	early.Cancel()
	if got := early.Run(20000); got != "canceled" {
		t.Errorf("a check canceled before its start: %s", got)
	}
	if spent := time.Since(started); spent > 5*time.Second {
		t.Errorf("the checks took %s", spent)
	}
}

// A check runs beside the engine of the VPN. The VPN keeps its server, its sockets and its log.
func TestProfileCheckBesideARunningEngine(t *testing.T) {
	site := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = io.WriteString(w, "through the server")
	}))
	defer site.Close()
	page := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusNoContent) }))
	defer page.Close()
	trust := x509.NewCertPool()
	trust.AddCert(page.Certificate())
	vpnPort, checkPort := freePort(t), freePort(t)
	for _, port := range []int{vpnPort, checkPort} {
		defer startServer(t, map[string]any{
			"listen": "127.0.0.1", "port": port, "protocol": "vless",
			"settings":       map[string]any{"decryption": "none", "clients": []any{map[string]string{"id": xhttpTestID}}},
			"streamSettings": map[string]any{"network": "xhttp", "security": "none", "xhttpSettings": map[string]any{"path": "/", "mode": "auto"}},
		}).Close()
	}

	loopback := net.IPv4(127, 0, 0, 1)
	item, cfg := parseLink(plainLink(vpnPort))
	port := configureRuntimeOutbound(cfg, loopback, true)
	localPort := freePort(t)
	config, err := buildEngineConfig(cfg, fmt.Sprintf(`[{"listen":"127.0.0.1","port":%d,"protocol":"dokodemo-door",
		"settings":{"address":"127.0.0.1","port":%d,"network":"tcp"}}]`, localPort, site.Listener.Addr().(*net.TCPAddr).Port))
	if err != nil {
		t.Fatal(err)
	}
	vpn := startEngine(t, config, func(*core.Instance) {})
	defer vpn.Close()
	xlog.RegisterHandler(engineDiag)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	var vpnSockets, checkSockets atomic.Int32
	target := &dialTarget{address: serverAddress(item, loopback, port), ctx: ctx, diag: newDiagnostics(time.Now),
		protector: protectFunc(func(int32) bool { vpnSockets.Add(1); return true })}
	dialer.allow(vpn, target)
	defer dialer.forget(vpn)
	browse := func() error {
		client := &http.Client{Timeout: 5 * time.Second, Transport: &http.Transport{DisableKeepAlives: true}}
		res, err := client.Get(fmt.Sprintf("http://127.0.0.1:%d/", localPort))
		if err != nil {
			return err
		}
		defer res.Body.Close()
		if body, err := io.ReadAll(res.Body); err != nil || string(body) != "through the server" {
			return fmt.Errorf("body %q, %v", body, err)
		}
		return nil
	}
	if err := browse(); err != nil {
		t.Fatalf("the VPN before the check: %v", err)
	}

	stop := make(chan struct{})
	browsed, logged := make(chan error, 1), make(chan int, 1)
	go func() {
		for {
			select {
			case <-stop:
				browsed <- nil
				return
			default:
			}
			if err := browse(); err != nil {
				browsed <- err
				return
			}
		}
	}()
	const warning = "a warning of the running engine"
	kept := func() (n int) {
		engineDiag.mu.Lock()
		defer engineDiag.mu.Unlock()
		for _, entry := range engineDiag.logs {
			if entry.Text == warning {
				n += entry.Repeat + 1
			}
		}
		return n
	}
	go func() {
		for n := 0; ; n++ {
			select {
			case <-stop:
				logged <- n
				return
			default:
				xlog.Record(&xlog.GeneralMessage{Severity: xlog.Severity_Warning, Content: warning})
			}
		}
	}()
	for range 5 {
		check := NewProfileCheck(plainLink(checkPort), "127.0.0.1", protectFunc(func(int32) bool { checkSockets.Add(1); return true }))
		check.pages, check.trust = []string{page.URL}, trust
		if ms, err := strconv.Atoi(check.Run(5000)); err != nil || ms < 1 {
			t.Errorf("the check beside the VPN: %d, %v", ms, err)
		}
	}
	close(stop)
	if err := <-browsed; err != nil {
		t.Errorf("the VPN during the check: %v", err)
	}
	if sent, got := <-logged, kept(); got != sent {
		t.Errorf("the log of the VPN has %d of %d messages", got, sent)
	}
	before := checkSockets.Load()
	if err := browse(); err != nil {
		t.Errorf("the VPN after the check: %v", err)
	}
	if before == 0 || checkSockets.Load() != before || vpnSockets.Load() == 0 {
		t.Errorf("sockets: VPN %d, check %d and then %d", vpnSockets.Load(), before, checkSockets.Load())
	}
	if len(dialer.targets) != 1 || dialer.target(vpn) != target {
		t.Error("the check changed the server of the VPN")
	}
}

// The engine of a check can write a message when it is already closed.
func TestALateMessageOfACheckStaysRedacted(t *testing.T) {
	NewProfileCheck(plainLink(freePort(t)), "127.0.0.1", allowSockets).Run(5000)
	for range maxCheckedProfiles - 1 {
		engineDiag.hide(newRedactor("vless://other@other.example.test:443"))
	}
	xlog.Record(&xlog.GeneralMessage{Severity: xlog.Severity_Warning, Content: "late: dial vpn.example.com failed"})
	report := engineDiag.snapshot()
	if !strings.Contains(report, "late: dial") || strings.Contains(report, "vpn.example.com") {
		t.Error("the late message is missing or shows the server")
	}
}
