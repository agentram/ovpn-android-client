package androidbridge

import (
	"encoding/json"
	"testing"

	"github.com/xtls/xray-core/infra/conf"
)

func TestTunInboundSniffsDestinationNames(t *testing.T) {
	var inbounds []conf.InboundDetourConfig
	if err := json.Unmarshal([]byte(tunInboundJSON()), &inbounds); err != nil {
		t.Fatal(err)
	}
	if len(inbounds) != 1 {
		t.Fatalf("inbounds = %d, want 1", len(inbounds))
	}
	sniffing := inbounds[0].SniffingConfig
	if sniffing == nil || !sniffing.Enabled || sniffing.RouteOnly {
		t.Fatalf("sniffing = %+v, want enabled with destination override", sniffing)
	}
	want := map[string]bool{"http": true, "tls": true, "quic": true}
	for _, protocol := range sniffing.DestOverride {
		delete(want, protocol)
	}
	if len(want) != 0 {
		t.Fatalf("destination override misses %v", want)
	}
	if _, err := inbounds[0].Build(); err != nil {
		t.Fatalf("build tun inbound: %v", err)
	}
}
