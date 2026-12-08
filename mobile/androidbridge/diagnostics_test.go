package androidbridge

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"net/url"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/xtls/xray-core/app/proxyman"
	xctx "github.com/xtls/xray-core/common/ctx"
	"github.com/xtls/xray-core/common/log"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/features/outbound"

	"ovpn/internal/model"
)

// linkSecrets returns every value of a fixture link that must never reach a report.
func linkSecrets(t *testing.T, link string) []string {
	t.Helper()
	u, err := url.Parse(link)
	if err != nil {
		t.Fatal(err)
	}
	secrets := []string{u.Hostname(), u.User.Username()}
	for key, values := range u.Query() {
		if !safeLinkKeys[key] && len(values[0]) >= 4 && values[0] != "none" {
			secrets = append(secrets, values[0])
		}
	}
	return secrets
}

func TestRedactorRemovesSecretsAndAddresses(t *testing.T) {
	link := fixtureLink(model.TransportProfileRealityTCPVision)
	r := newRedactor(link, "203.0.113.7")
	secrets := append(linkSecrets(t, link), "203.0.113.7", "2001:db8::42", "198.51.100.23",
		"https://sub.example.test/s/0123456789abcdef", "f81d4fae-7dec-11d0-a765-00a0c91e6bf6",
		"Zm9vYmFyYmF6cXV4MTIzNDU2Nzg5MDEyMzQ1Ng")
	text := "dial tcp 203.0.113.7:443 > " + strings.Join(secrets, " | ") + " [2001:db8::42]:8443 vpn.example.test"
	got := r.text(text)
	for _, secret := range secrets {
		if strings.Contains(strings.ToLower(got), strings.ToLower(secret)) {
			t.Errorf("redacted text keeps %q: %s", secret, got)
		}
	}
	for _, kept := range []string{"dial tcp", "<server>:443", "<ipv6>", "<url>", "<uuid>"} {
		if !strings.Contains(got, kept) {
			t.Errorf("redacted text lacks %q: %s", kept, got)
		}
	}
	if got := r.text("read 12:34:56 www.example.com:443 timeout"); got != "read 12:34:56 www.example.com:443 timeout" {
		t.Errorf("ordinary text changed: %s", got)
	}
	// Only the encryption value carries key material after its last dot; a name
	// suffix from another parameter must not hide unrelated words.
	named := newRedactor("vless://f81d4fae-7dec-11d0-a765-00a0c91e6bf6@vpn.example.test:443?type=tcp&security=tls&sni=cover.example.online")
	if got := named.text("online shop.example.online:443"); got != "online shop.example.online:443" {
		t.Errorf("name suffix redacted: %s", got)
	}
	if got := r.siteHost("VPN.Example.Test"); got != "<server>" {
		t.Errorf("server host = %q", got)
	}
	if got := r.siteHost("203.0.113.7"); got != "<server>" {
		t.Errorf("endpoint = %q", got)
	}
	if got := r.siteHost("www.Example.com"); got != "www.example.com" {
		t.Errorf("site host = %q", got)
	}
	if got := r.siteHost("bad host/path"); got != "<invalid>" {
		t.Errorf("invalid host = %q", got)
	}
}

func TestDescribeLinkOmitsSecrets(t *testing.T) {
	encryption, _ := vlessEncryptionPair(t)
	cases := map[string]struct {
		link string
		want profileShape
	}{
		"tls": {fixtureLink(model.TransportProfileTLSSelfSNIWeb), profileShape{Network: "tcp", Security: "tls",
			Encryption: "none", Flow: "xtls-rprx-vision", Port: 443, HostKind: "domain"}},
		"reality": {fixtureLink(model.TransportProfileRealityTCPVision), profileShape{Network: "tcp", Security: "reality",
			Encryption: "none", Flow: "xtls-rprx-vision", HostKind: "domain", ServerName: "different"}},
		"plain xhttp": {fixtureLink(model.TransportProfilePlainXHTTP), profileShape{Network: "xhttp", Security: "none",
			Encryption: "none", XHTTPMode: "auto", HostKind: "domain"}},
		"encrypted xhttp": {encryptedLink(encryption), profileShape{Network: "xhttp", Security: "none",
			VLESSEncryption: true, Encryption: "mlkem768x25519plus", Flow: "xtls-rprx-vision", XHTTPMode: "auto", HostKind: "domain"}},
	}
	for name, tc := range cases {
		raw := DescribeLink(tc.link)
		var got profileShape
		if err := json.Unmarshal([]byte(raw), &got); err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		if got.Network != tc.want.Network || got.Security != tc.want.Security || got.VLESSEncryption != tc.want.VLESSEncryption ||
			got.Encryption != tc.want.Encryption || got.Flow != tc.want.Flow || got.XHTTPMode != tc.want.XHTTPMode ||
			got.HostKind != tc.want.HostKind || got.Issue != "" || got.Port == 0 ||
			(tc.want.ServerName != "" && got.ServerName != tc.want.ServerName) {
			t.Errorf("%s: shape %+v", name, got)
		}
		for _, secret := range linkSecrets(t, tc.link) {
			if strings.Contains(raw, secret) {
				t.Errorf("%s: description keeps %q: %s", name, secret, raw)
			}
		}
	}
	if got := describeLink("https://example.test/"); got.Issue != "invalid_profile" {
		t.Errorf("invalid link shape %+v", got)
	}
}

func encryptedLink(encryption string) string {
	link := fixtureLink(model.TransportProfilePlainXHTTP)
	link = strings.Replace(link, "encryption=none", "encryption="+url.QueryEscape(encryption), 1)
	return strings.Replace(link, "mode=auto", "mode=auto&flow=xtls-rprx-vision", 1)
}

type fakeClock struct{ t time.Time }

func (c *fakeClock) now() time.Time { return c.t }

func connContext(id uint32, host string, port int) context.Context {
	ctx := xctx.ContextWithID(context.Background(), xctx.ID(id))
	target := xnet.TCPDestination(xnet.ParseAddress(host), xnet.Port(port))
	return session.ContextWithOutbounds(ctx, []*session.Outbound{{Target: target}})
}

func TestSiteTraceRecordsNamesOutcomesAndTiming(t *testing.T) {
	clock := &fakeClock{t: time.Date(2026, 12, 8, 10, 0, 0, 0, time.UTC)}
	d := newDiagnostics(clock.now)
	link := fixtureLink(model.TransportProfileTLSSelfSNIWeb)
	d.beginSession(link, net.ParseIP("203.0.113.7"))
	d.startResult("", 120*time.Millisecond)
	d.carrierDial(nil, 40*time.Millisecond, net.ParseIP("203.0.113.7"))
	d.carrierDial(nil, 30*time.Millisecond, net.ParseIP("203.0.113.7"))
	d.carrierDial(errBlockedSocket, time.Millisecond, net.ParseIP("203.0.113.7"))
	if !d.startSites() || d.startSites() {
		t.Fatal("site recording did not start exactly once")
	}

	clock.t = clock.t.Add(time.Second)
	ok := d.openConn(connContext(7, "www.example.com", 443))
	clock.t = clock.t.Add(80 * time.Millisecond)
	ok.up.Add(500)
	ok.down.Add(1200)
	d.firstResponse(ok)

	failed := d.openConn(connContext(8, "blocked.example.net", 443))
	failed.up.Add(300)
	d.Handle(&log.GeneralMessage{Severity: log.Severity_Info,
		Content: "[8] app/proxyman/outbound: failed to process outbound traffic > dial tcp 203.0.113.7:443: i/o timeout"})
	d.Handle(&log.GeneralMessage{Severity: log.Severity_Info, Content: "[9] app/dispatcher: taking detour [vpn]"})
	d.Handle(&log.GeneralMessage{Severity: log.Severity_Warning, Content: "transport/internet: uuid " + linkSecrets(t, link)[1]})
	server := d.openConn(connContext(9, "vpn.example.test", 443))
	clock.t = clock.t.Add(time.Second)
	d.closeConn(ok)
	d.closeConn(failed)
	open := d.openConn(connContext(10, "2001:db8::1", 853))

	var sites siteReport
	if err := json.Unmarshal([]byte(d.finishSites()), &sites); err != nil {
		t.Fatal(err)
	}
	d.closeConn(server)
	d.closeConn(open)
	hosts := map[string]*siteHost{}
	for _, h := range sites.Hosts {
		hosts[h.Host] = h
	}
	if h := hosts["www.example.com"]; h == nil || h.Succeeded != 1 || h.Port != 443 || h.Network != "tcp" ||
		h.FastestResponseMs == nil || *h.FastestResponseMs != 80 {
		t.Errorf("working site = %+v", h)
	}
	if h := hosts["blocked.example.net"]; h == nil || h.Failed != 1 || h.Outcomes["timeout"] != 1 {
		t.Errorf("failed site = %+v", h)
	}
	if h := hosts["<server>"]; h == nil || h.Outcomes["open"] != 1 {
		t.Errorf("server connection = %+v", h)
	}
	if h := hosts["2001:db8::1"]; h == nil || h.Port != 853 {
		t.Errorf("IP literal = %+v", h)
	}
	if sites.DurationMs != 2080 || len(sites.Connections) != 4 || sites.Connections[0].AtMs != 1000 {
		t.Errorf("trace timing: %+v", sites)
	}

	var snap diagSnapshot
	raw := d.snapshot()
	if err := json.Unmarshal([]byte(raw), &snap); err != nil {
		t.Fatal(err)
	}
	s := snap.Sessions[0]
	if !snap.Running || s.StartCode != "ok" || s.Connections != 4 || s.FailedConnections != 1 ||
		s.ConnectionErrors["timeout"] != 1 || s.BytesUp != 800 || s.BytesDown != 1200 ||
		s.CarrierDials["connected"] != 2 || s.CarrierDials["socket_protection"] != 1 ||
		s.FirstResponseMs == nil || *s.FirstResponseMs != 1080 || s.Profile.Security != "tls" {
		t.Errorf("session = %+v", s)
	}
	kinds := []string{}
	for _, e := range snap.Timeline {
		kinds = append(kinds, e.Kind+":"+e.Code)
	}
	if strings.Join(kinds, ",") != "session_start:tcp/tls,engine_start:ok,carrier_dial:connected,carrier_dial:socket_protection,first_response:" {
		t.Errorf("timeline = %v", kinds)
	}
	if len(snap.Log) != 2 || !strings.Contains(snap.Log[0].Text, "<server>:443: i/o timeout") ||
		strings.HasPrefix(snap.Log[0].Text, "[") {
		t.Errorf("log = %+v", snap.Log)
	}
	for _, secret := range append(linkSecrets(t, link), "203.0.113.7") {
		if strings.Contains(raw, secret) {
			t.Errorf("snapshot keeps %q: %s", secret, raw)
		}
	}
	d.endSession()
	if d.finishSites() != "" {
		t.Error("finished trace returned twice")
	}
}

func TestDiagnosticsStayBounded(t *testing.T) {
	d := newDiagnostics(time.Now)
	for i := 0; i < maxDiagSessions+3; i++ {
		d.beginSession(fixtureLink(model.TransportProfilePlainXHTTP), net.ParseIP("192.0.2.1"))
	}
	for i := 0; i < maxDiagEvents*2; i++ {
		d.carrierDial(errors.New("boom"), 0, nil)
	}
	for i := 0; i < maxDiagLogs*2; i++ {
		d.Handle(&log.GeneralMessage{Severity: log.Severity_Warning, Content: "warning " + strconv.Itoa(i) + strings.Repeat(" word", 100)})
	}
	d.Handle(&log.GeneralMessage{Severity: log.Severity_Warning, Content: "same"})
	d.Handle(&log.GeneralMessage{Severity: log.Severity_Warning, Content: "same"})
	d.Handle(&log.GeneralMessage{Severity: log.Severity_Debug, Content: "debug"})
	var snap diagSnapshot
	if err := json.Unmarshal([]byte(d.snapshot()), &snap); err != nil {
		t.Fatal(err)
	}
	if len(snap.Sessions) != maxDiagSessions || len(snap.Timeline) != maxDiagEvents || snap.DroppedEvents == 0 ||
		len(snap.Log) != maxDiagLogs || snap.DroppedLogs == 0 || snap.Log[len(snap.Log)-1].Repeat != 1 {
		t.Errorf("bounds: sessions %d events %d/%d logs %d/%d", len(snap.Sessions), len(snap.Timeline), snap.DroppedEvents,
			len(snap.Log), snap.DroppedLogs)
	}
	for _, line := range snap.Log {
		if len([]rune(line.Text)) > maxDiagLogLine+1 {
			t.Fatalf("log line not truncated: %d", len(line.Text))
		}
	}
	if d.startSites() {
		for i := 0; i < maxSiteConnections+20; i++ {
			c := d.openConn(connContext(uint32(i+1), "h"+strings.Repeat("a", i%200)+".example", 443))
			d.closeConn(c)
		}
	}
	var sites siteReport
	if err := json.Unmarshal([]byte(d.finishSites()), &sites); err != nil {
		t.Fatal(err)
	}
	if len(sites.Connections) != maxSiteConnections || sites.DroppedConns != 20 ||
		len(sites.Hosts) != maxSiteHosts || sites.DroppedHosts == 0 {
		t.Errorf("site bounds: %d conns (%d dropped), %d hosts (%d dropped)", len(sites.Connections), sites.DroppedConns,
			len(sites.Hosts), sites.DroppedHosts)
	}
}

func TestConnectionErrorCodes(t *testing.T) {
	for text, want := range map[string]string{
		"failed to process outbound traffic > dial tcp: i/o timeout":                             "timeout",
		"failed to process outbound traffic > connect: connection refused":                       "refused",
		"failed to process outbound traffic > read: connection reset by peer":                    "reset",
		"failed to process outbound traffic > outbound socket blocked":                           "socket_protection",
		"failed to process outbound traffic > REALITY: processed invalid connection":             "reality",
		"failed to process outbound traffic > tls: handshake failure":                            "tls",
		"failed to process outbound traffic > failed to find an available destination > retry":   "dial",
		"failed to process outbound traffic > failed to decode response header > unexpected EOF": "bad_response",
		"failed to process outbound traffic > unexpected EOF":                                    "eof",
		"failed to process outbound traffic > something else":                                    "error",
	} {
		if got := connectionError(text); got != want {
			t.Errorf("%q = %s, want %s", text, got, want)
		}
	}
}

type senderOnly struct {
	outbound.Handler
	settings *serial.TypedMessage
}

func (h senderOnly) SenderSettings() *serial.TypedMessage { return h.settings }

func TestMultiplexedOutboundIsNotObserved(t *testing.T) {
	if muxEnabled(senderOnly{}) {
		t.Error("handler without sender settings reported as multiplexed")
	}
	plain := serial.ToTypedMessage(&proxyman.SenderConfig{})
	if muxEnabled(senderOnly{settings: plain}) {
		t.Error("plain sender reported as multiplexed")
	}
	mux := serial.ToTypedMessage(&proxyman.SenderConfig{MultiplexSettings: &proxyman.MultiplexingConfig{Enabled: true}})
	if !muxEnabled(senderOnly{settings: mux}) {
		t.Error("multiplexed sender not detected")
	}
}
