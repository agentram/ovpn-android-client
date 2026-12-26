package androidbridge

import (
	"crypto/x509"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"time"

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
