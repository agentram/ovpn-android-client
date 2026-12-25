package androidbridge

import (
	"encoding/base64"
	"encoding/json"
	"net"
	"strings"
	"testing"

	"github.com/xtls/xray-core/infra/conf"

	"xraykeeper/internal/model"
	"xraykeeper/internal/xraycfg"
)

func fixtureLink(transport string) string {
	return xraycfg.BuildVLESSLink(xraycfg.LinkInput{
		Profile: transport, Address: "vpn.example.test", ServerName: "sni.example.test",
		UUID: "389fa2c5-8d43-47fc-a223-1bd35ed2f02b", ShortID: "ab0123456789abcd",
		Password:    base64.RawURLEncoding.EncodeToString([]byte("0123456789abcdefghijklmnopqrstuv")),
		Fingerprint: "chrome", Label: "Example node",
	})
}

func TestXrayKeeperImports(t *testing.T) {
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
		if row := result.Profiles[2]; row.Issue != "" || row.Link == "" || row.ID == "" {
			t.Fatalf("plain XHTTP must be importable: %+v", row)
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
			remote := cfg.Outbounds[0]["settings"].(map[string]any)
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
			if got, _ := remote["flow"].(string); got != test.want {
				t.Fatalf("runtime flow = %q, want %q", got, test.want)
			}
			if again, _ := parseLink(link); again != imported || strings.Contains(imported.Link, "-udp443") {
				t.Fatal("runtime flow leaked into the profile or its identity")
			}
		})
	}
}

// Saved profiles and the selected one are found by these IDs. The values come from the
// bridge on Core 1.18.2; an update of the app must not change them.
func TestProfileIDsSurviveUpdates(t *testing.T) {
	const marked = "&support-x25519mlkem768=true"
	reality := fixtureLink(model.TransportProfileRealityTCPVision)
	if !strings.Contains(reality, marked) {
		t.Fatal("Core no longer marks REALITY links; drop the parameter from this test")
	}
	encrypted := xraycfg.BuildVLESSLink(xraycfg.LinkInput{
		Profile: model.TransportProfileVLESSEncXHTTP, Address: "vpn.example.com", UUID: xhttpTestID, Flow: "xtls-rprx-vision",
		Encryption: "mlkem768x25519plus.native.0rtt." + base64.RawURLEncoding.EncodeToString([]byte("0123456789abcdefghijklmnopqrstuv")),
	})
	for _, test := range []struct{ name, link, want string }{
		{"TLS", fixtureLink(model.TransportProfileTLSSelfSNIWeb), "998c92f270b926f11f4c0c642036cbb6a7c836aa53c8128720364e430b95e5b9"},
		{"REALITY", reality, "71ce602641588dd53c3d85c0e1be5b88b7d0c6217fb86c285f8e317bec1dc240"},
		{"REALITY link from before Core 1.22.0", strings.Replace(reality, marked, "", 1), "71ce602641588dd53c3d85c0e1be5b88b7d0c6217fb86c285f8e317bec1dc240"},
		{"plain XHTTP", fixtureLink(model.TransportProfilePlainXHTTP), "b98463e1ab14fb5f051c238034288a7b659bd706c332a25754ac10b33b2042b7"},
		{"XHTTP with VLESS Encryption", encrypted, "5ff7fa12669ed6e1efb64cd1ac7c993dbe100659614a610205510c5ee7e735ef"},
	} {
		if item, _ := parseLink(test.link); item.Issue != "" || item.ID != test.want {
			t.Errorf("%s: issue %q, ID %s, want %s", test.name, item.Issue, item.ID, test.want)
		}
	}
	for name, link := range map[string]string{
		"unknown value":  strings.Replace(reality, marked, "&support-x25519mlkem768=maybe", 1),
		"not REALITY":    strings.Replace(fixtureLink(model.TransportProfileTLSSelfSNIWeb), "#", marked+"#", 1),
		"unknown option": strings.Replace(reality, "#", "&allowInsecure=1#", 1),
	} {
		if item, _ := parseLink(link); item.Issue != "unsupported_profile" || item.Link != "" {
			t.Errorf("%s accepted: %+v", name, item)
		}
	}
}
