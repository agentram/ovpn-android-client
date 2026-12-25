package androidbridge

import (
	"context"
	"crypto/mlkem"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/xtls/xray-core/app/proxyman"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/infra/conf"
	"github.com/xtls/xray-core/transport/internet"

	_ "github.com/xtls/xray-core/app/dispatcher"
	_ "github.com/xtls/xray-core/app/proxyman/inbound"
	_ "github.com/xtls/xray-core/app/proxyman/outbound"
	_ "github.com/xtls/xray-core/proxy/dokodemo"
	_ "github.com/xtls/xray-core/proxy/freedom"
	_ "github.com/xtls/xray-core/proxy/vless/inbound"
	vless "github.com/xtls/xray-core/proxy/vless/outbound"
	_ "github.com/xtls/xray-core/transport/internet/splithttp"
	"github.com/xtls/xray-core/transport/internet/tls"

	"xraykeeper/internal/model"
	"xraykeeper/internal/xraycfg"
)

const xhttpTestID = "389fa2c5-8d43-47fc-a223-1bd35ed2f02b"

func TestXHTTPImports(t *testing.T) {
	encryption, _ := vlessEncryptionPair(t)
	encrypted := xraycfg.BuildVLESSLink(xraycfg.LinkInput{
		Profile: model.TransportProfileVLESSEncXHTTP, Address: "vpn.example.test", UUID: xhttpTestID,
		Encryption: encryption, Flow: "xtls-rprx-vision", Label: "Encrypted",
	})
	plain := fixtureLink(model.TransportProfilePlainXHTTP)
	for name, link := range map[string]string{"plain": plain, "VLESS Encryption": encrypted} {
		item, cfg := parseLink(link)
		if item.Issue != "" || item.Transport != "xhttp" || item.Link == "" || len(cfg.Outbounds) != 1 {
			t.Errorf("%s XHTTP rejected: %+v", name, item)
		}
	}
	for name, link := range map[string]string{
		"TLS security":       strings.Replace(plain, "security=none", "security=tls&sni=sni.example.test&fp=chrome", 1),
		"unknown mode":       strings.Replace(plain, "mode=auto", "mode=grpc", 1),
		"relative path":      strings.Replace(plain, "path=%2F", "path=api", 1),
		"flow without VLESS": strings.Replace(plain, "mode=auto", "mode=auto&flow=xtls-rprx-vision", 1),
		"unknown encryption": strings.Replace(encrypted, "encryption=mlkem768x25519plus", "encryption=aes", 1),
		"unknown parameter":  strings.Replace(plain, "mode=auto", "mode=auto&extra=1", 1),
	} {
		if item, _ := parseLink(link); item.Issue == "" || item.Link != "" {
			t.Errorf("%s accepted: %+v", name, item)
		}
	}
}

// TestXHTTPThroughProtectedDialer runs both XrayKeeper XHTTP profiles end to end: the client engine
// dials only through the protected dialer, as on a phone, and fetches a page through the server.
func TestXHTTPThroughProtectedDialer(t *testing.T) {
	site := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = io.WriteString(w, "through xhttp")
	}))
	defer site.Close()
	sitePort := site.Listener.Addr().(*net.TCPAddr).Port
	encryption, decryption := vlessEncryptionPair(t)

	for _, tc := range []struct {
		name, profile, flow, encryption, decryption string
	}{
		{"plain", model.TransportProfilePlainXHTTP, "", "", "none"},
		{"VLESS Encryption", model.TransportProfileVLESSEncXHTTP, "xtls-rprx-vision", encryption, decryption},
	} {
		t.Run(tc.name, func(t *testing.T) {
			serverPort := freePort(t)
			server := startXray(t, map[string]any{
				"log": map[string]string{"loglevel": "none"},
				"inbounds": []any{map[string]any{
					"listen": "127.0.0.1", "port": serverPort, "protocol": "vless",
					"settings": map[string]any{"decryption": tc.decryption, "clients": []any{
						map[string]string{"id": xhttpTestID, "flow": tc.flow},
					}},
					"streamSettings": map[string]any{"network": "xhttp", "security": "none",
						"xhttpSettings": map[string]any{"path": "/", "mode": "auto"}},
				}},
				// Freedom refuses private destinations unless a firewall rule allows them.
				"outbounds": []any{map[string]any{"protocol": "freedom", "settings": map[string]any{
					"firewall": []any{map[string]any{"action": "allow", "ip": []string{"127.0.0.1"}}},
				}}},
			})
			defer server.Close()

			link := xraycfg.BuildVLESSLink(xraycfg.LinkInput{
				Profile: tc.profile, Address: "vpn.example.com", Port: serverPort, UUID: xhttpTestID,
				Encryption: tc.encryption, Flow: tc.flow, Label: tc.name,
			})
			item, cfg := parseLink(link)
			if item.Issue != "" {
				t.Fatalf("profile rejected: %s", item.Issue)
			}
			configureRuntimeOutbound(cfg, net.IPv4(127, 0, 0, 1), true)
			localPort := freePort(t)
			config, err := buildEngineConfig(cfg, fmt.Sprintf(`[{"listen":"127.0.0.1","port":%d,"protocol":"dokodemo-door",
				"settings":{"address":"127.0.0.1","port":%d,"network":"tcp"}}]`, localPort, sitePort))
			if err != nil {
				t.Fatal(err)
			}
			diag := newDiagnostics(time.Now)
			diag.beginSession(link, net.IPv4(127, 0, 0, 1))
			client := startEngine(t, config, func(instance *core.Instance) {
				if !observeOutbound(instance, diag) {
					t.Fatal("VPN outbound was not observed")
				}
			})
			defer client.Close()
			diag.startSites()

			var mu sync.Mutex
			var outcomes []traceDialOutcome
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			protected := &protectedDialer{engine: client, target: &dialTarget{
				address:   xnet.TCPDestination(xnet.LocalHostIP, xnet.Port(serverPort)),
				protector: protectFunc(func(int32) bool { return true }), ctx: ctx,
				trace: func(outcome traceDialOutcome, _ time.Duration) {
					mu.Lock()
					outcomes = append(outcomes, outcome)
					mu.Unlock()
				},
			}}
			internet.UseAlternativeSystemDialer(&engineDialer{client: client, protected: protected})
			defer internet.UseAlternativeSystemDialer(nil)

			res, err := (&http.Client{Timeout: 10 * time.Second}).Get(fmt.Sprintf("http://127.0.0.1:%d/", localPort))
			if err != nil {
				t.Fatalf("request through %s: %v", tc.name, err)
			}
			body, _ := io.ReadAll(res.Body)
			_ = res.Body.Close()
			if string(body) != "through xhttp" {
				t.Fatalf("body = %q", body)
			}
			assertObservedSite(t, diag, sitePort)
			mu.Lock()
			defer mu.Unlock()
			if len(outcomes) == 0 {
				t.Fatal("client did not dial through the protected dialer")
			}
			for _, outcome := range outcomes {
				if outcome != traceDialConnected {
					t.Fatalf("protected dial outcome %v", outcome)
				}
			}
		})
	}
}

// engineDialer sends the client engine's dials to the protected dialer and lets the
// in-process test server dial its destination directly.
type engineDialer struct {
	client    *core.Instance
	protected *protectedDialer
}

func (d *engineDialer) Dial(ctx context.Context, src xnet.Address, dest xnet.Destination, sockopt *internet.SocketConfig) (net.Conn, error) {
	if core.FromContext(ctx) == d.client {
		return d.protected.Dial(ctx, src, dest, sockopt)
	}
	var dialer net.Dialer
	return dialer.DialContext(ctx, dest.Network.SystemString(), dest.NetAddr())
}

func (*engineDialer) DestIpAddress() xnet.IP { return nil }

func startXray(t *testing.T, config map[string]any) *core.Instance {
	t.Helper()
	raw, err := json.Marshal(config)
	if err != nil {
		t.Fatal(err)
	}
	var parsed conf.Config
	if err := json.Unmarshal(raw, &parsed); err != nil {
		t.Fatal(err)
	}
	built, err := parsed.Build()
	if err != nil {
		t.Fatal(err)
	}
	return startEngine(t, built, nil)
}

// assertObservedSite checks that the observed outbound accounted for the page
// fetched through the tunnel. The test site shares the server's loopback
// address, so the report names it as the server.
func assertObservedSite(t *testing.T, diag *diagnostics, port int) {
	t.Helper()
	var sites siteReport
	if err := json.Unmarshal([]byte(diag.finishSites()), &sites); err != nil {
		t.Fatal(err)
	}
	if len(sites.Hosts) != 1 {
		t.Fatalf("observed %d sites", len(sites.Hosts))
	}
	if h := sites.Hosts[0]; h.Host != "<server>" || h.Port != port || h.Network != "tcp" || h.BytesUp == 0 ||
		h.BytesDown == 0 || h.Failed != 0 || h.FastestResponseMs == nil {
		t.Fatalf("observed site = %+v", *h)
	}
	var snap diagSnapshot
	if err := json.Unmarshal([]byte(diag.snapshot()), &snap); err != nil {
		t.Fatal(err)
	}
	if s := snap.Sessions[0]; s.Connections != 1 || s.BytesUp == 0 || s.BytesDown == 0 || s.FirstResponseMs == nil {
		t.Fatalf("observed session = %+v", s)
	}
}

func startEngine(t *testing.T, config *core.Config, prepare func(*core.Instance)) *core.Instance {
	t.Helper()
	instance, err := core.New(config)
	if err != nil {
		t.Fatal(err)
	}
	if prepare != nil {
		prepare(instance)
	}
	if err := instance.Start(); err != nil {
		t.Fatal(err)
	}
	return instance
}

func freePort(t *testing.T) int {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	return l.Addr().(*net.TCPAddr).Port
}

// vlessEncryptionPair returns a client encryption and server decryption pair in the form
// `xray vlessenc` prints for ML-KEM-768 authentication.
func vlessEncryptionPair(t *testing.T) (string, string) {
	t.Helper()
	seed := make([]byte, mlkem.SeedSize)
	if _, err := rand.Read(seed); err != nil {
		t.Fatal(err)
	}
	key, err := mlkem.NewDecapsulationKey768(seed)
	if err != nil {
		t.Fatal(err)
	}
	enc := base64.RawURLEncoding.EncodeToString
	return "mlkem768x25519plus.native.0rtt." + enc(key.EncapsulationKey().Bytes()),
		"mlkem768x25519plus.native.600s." + enc(seed)
}

// Xray itself refuses plain VLESS for a public server, and treats example.test as private.
func TestPublicServersWorkWithEveryProfile(t *testing.T) {
	encryption, _ := vlessEncryptionPair(t)
	links := map[string]string{}
	for _, in := range []xraycfg.LinkInput{
		{Profile: model.TransportProfileTLSSelfSNIWeb},
		{Profile: model.TransportProfileRealityTCPVision},
		{Profile: model.TransportProfilePlainXHTTP},
		{Profile: model.TransportProfileVLESSEncXHTTP, Encryption: encryption, Flow: "xtls-rprx-vision"},
	} {
		in.Address, in.ServerName, in.UUID, in.Fingerprint = "vpn.example.com", "sni.example.com", xhttpTestID, "chrome"
		in.ShortID = "ab0123456789abcd"
		in.Password = base64.RawURLEncoding.EncodeToString([]byte("0123456789abcdefghijklmnopqrstuv"))
		links[in.Profile] = xraycfg.BuildVLESSLink(in)
	}
	for name, link := range links {
		t.Run(name, func(t *testing.T) {
			item, cfg := parseLink(link)
			if item.Issue != "" {
				t.Fatalf("profile rejected: %s", item.Issue)
			}
			if literal, _ := parseLink(strings.Replace(link, "vpn.example.com", "203.0.113.10", 1)); literal.Issue != "" {
				t.Fatalf("server without a domain rejected: %s", literal.Issue)
			}
			configureRuntimeOutbound(cfg, net.ParseIP("203.0.113.10"), true)
			config, err := buildEngineConfig(cfg, "")
			if err != nil {
				t.Fatal(err)
			}
			message, err := config.Outbound[0].ProxySettings.GetInstance()
			if err != nil {
				t.Fatal(err)
			}
			if got := message.(*vless.Config).Vnext.Address.AsAddress().String(); got != "203.0.113.10" {
				t.Fatalf("engine connects to %s", got)
			}
			if name == model.TransportProfileTLSSelfSNIWeb {
				sender, err := config.Outbound[0].SenderSettings.GetInstance()
				if err != nil {
					t.Fatal(err)
				}
				security, err := sender.(*proxyman.SenderConfig).StreamSettings.GetEffectiveSecuritySettings()
				if err != nil {
					t.Fatal(err)
				}
				if !security.(*tls.Config).UseSystemCa {
					t.Fatal("the engine does not use the certificates of the system")
				}
			}
			startEngine(t, config, nil).Close()
		})
	}
	var all []string
	for _, link := range links {
		all = append(all, link)
	}
	if got := inspect(strings.Join(all, "\n")); got.Issue != "" || len(got.Profiles) != len(links) {
		t.Fatalf("subscription: issue %q, %d profiles", got.Issue, len(got.Profiles))
	}
}
