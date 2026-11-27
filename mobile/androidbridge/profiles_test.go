package androidbridge

import (
	"encoding/base64"
	"encoding/json"
	"net"
	"strings"
	"testing"

	"github.com/xtls/xray-core/infra/conf"

	"ovpn/internal/model"
	"ovpn/internal/xraycfg"
)

func fixtureLink(transport string) string {
	return xraycfg.BuildVLESSLink(xraycfg.LinkInput{
		Profile: transport, Address: "vpn.example.test", ServerName: "sni.example.test",
		UUID: "389fa2c5-8d43-47fc-a223-1bd35ed2f02b", ShortID: "ab0123456789abcd",
		Password:    base64.RawURLEncoding.EncodeToString([]byte("0123456789abcdefghijklmnopqrstuv")),
		Fingerprint: "chrome", Label: "Example node",
	})
}

func TestOVPNImports(t *testing.T) {
	tls := fixtureLink(model.TransportProfileTLSSelfSNIWeb)
	reality := fixtureLink(model.TransportProfileRealityTCPVision)
	plain := fixtureLink(model.TransportProfilePlainXHTTP)
	mixed := strings.Join([]string{tls, reality, plain}, "\r\n")
	for _, input := range []string{mixed, base64.StdEncoding.EncodeToString([]byte(mixed)), base64.RawStdEncoding.EncodeToString([]byte(mixed))} {
		result := inspect(input)
		if result.Issue != "" || len(result.Profiles) != 3 {
			t.Fatalf("unexpected import result: issue=%q rows=%d", result.Issue, len(result.Profiles))
		}
		for i, want := range []string{"tls", "reality", "xhttp"} {
			if result.Profiles[i].Transport != want {
				t.Fatalf("row %d transport = %q, want %q", i, result.Profiles[i].Transport, want)
			}
		}
		if row := result.Profiles[2]; row.Issue != "xhttp_unencrypted" || row.Link != "" {
			t.Fatal("unprotected XHTTP must remain incompatible")
		}
	}
}

func TestEffectiveIdentityAndRejectedChanges(t *testing.T) {
	valid := fixtureLink(model.TransportProfileTLSSelfSNIWeb)
	first, _ := parseLink(valid)
	renamed, _ := parseLink(strings.Split(valid, "#")[0] + "#Renamed")
	rekeyed, _ := parseLink(strings.Replace(valid, "389fa2c5", "516c2e13", 1))
	if first.ID == "" || first.ID != renamed.ID || first.ID == rekeyed.ID {
		t.Fatal("identity must depend on connection settings and ignore labels")
	}
	for _, test := range []struct{ name, input, want string }{
		{"body limit", strings.Repeat("a", maxImportBytes+1), "too_large"},
		{"profile limit", strings.Repeat(valid+"\n", maxProfiles+1), "too_many"},
		{"truncated link", valid + "\nvless://broken", "invalid_profile"},
		{"duplicate parameter", strings.Replace(valid, "type=tcp", "type=tcp&type=xhttp", 1), "invalid_profile"},
		{"invalid REALITY key", strings.Replace(fixtureLink(model.TransportProfileRealityTCPVision),
			base64.RawURLEncoding.EncodeToString([]byte("0123456789abcdefghijklmnopqrstuv")), "broken", 1), "invalid_profile"},
	} {
		t.Run(test.name, func(t *testing.T) {
			if got := inspect(test.input); got.Issue != test.want || len(got.Profiles) != 0 {
				t.Fatalf("issue=%q rows=%d, want %q and zero rows", got.Issue, len(got.Profiles), test.want)
			}
		})
	}
	for _, suffix := range []string{"&allowInsecure=1", "&encryption=none"} {
		modified := strings.Replace(valid, "#", suffix+"#", 1)
		if got, _ := parseLink(modified); got.Link != "" || got.ID != "" {
			t.Fatal("TLS overrides and duplicate encryption must not be accepted")
		}
	}
}

func TestRuntimeVisionUDP443DoesNotChangeImportedProfiles(t *testing.T) {
	for _, test := range []struct {
		transport string
		android   bool
		want      string
	}{
		{model.TransportProfileTLSSelfSNIWeb, true, "xtls-rprx-vision-udp443"},
		{model.TransportProfileRealityTCPVision, true, "xtls-rprx-vision-udp443"},
		{model.TransportProfileTLSSelfSNIWeb, false, "xtls-rprx-vision"},
	} {
		t.Run(test.transport+"/"+test.want, func(t *testing.T) {
			link := fixtureLink(test.transport)
			imported, cfg := parseLink(link)
			if imported.Issue != "" || imported.ID == "" {
				t.Fatal("fixture could not be imported")
			}
			remote := cfg.Outbounds[0]["settings"].(map[string]any)["vnext"].([]any)[0].(map[string]any)
			expectedPort := remote["port"].(int)
			if port := configureRuntimeOutbound(cfg, net.ParseIP("192.0.2.1"), test.android); port != expectedPort {
				t.Fatalf("wrong outbound port: %d", port)
			}
			raw, err := cfg.JSON()
			if err != nil {
				t.Fatal(err)
			}
			var parsed conf.Config
			if err := json.Unmarshal(raw, &parsed); err != nil {
				t.Fatal(err)
			}
			if _, err := parsed.OutboundConfigs[0].Build(); err != nil {
				t.Fatal("pinned Xray rejected the runtime outbound")
			}
			user := remote["users"].([]any)[0].(map[string]any)
			if got, _ := user["flow"].(string); got != test.want {
				t.Fatalf("runtime flow = %q, want %q", got, test.want)
			}
			if again, _ := parseLink(link); again != imported || strings.Contains(imported.Link, "-udp443") {
				t.Fatal("runtime flow leaked into the profile or its identity")
			}
		})
	}
}
