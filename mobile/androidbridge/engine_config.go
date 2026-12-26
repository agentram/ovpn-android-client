package androidbridge

import (
	"encoding/json"
	"errors"
	"maps"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/infra/conf"
	vless "github.com/xtls/xray-core/proxy/vless/outbound"

	"xraykeeper/internal/clientcfg"
)

// buildEngineConfig turns a client configuration and optional inbounds into the
// configuration of the engine.
//
// Xray refuses to build VLESS without TLS or VLESS Encryption for a public server.
// XrayKeeper offers plain XHTTP as the last fallback for networks that block everything
// else, so the outbound is built for a private placeholder and gets the address of
// the server afterwards. All other checks of the engine apply.
func buildEngineConfig(cfg clientcfg.Config, inbounds string) (*core.Config, error) {
	vpn := maps.Clone(cfg.Outbounds[0])
	settings := maps.Clone(vpn["settings"].(map[string]any))
	address, _ := settings["address"].(string)
	if address == "" {
		return nil, errors.New("no server address")
	}
	isVLESS := vpn["protocol"] == "vless"
	if isVLESS {
		settings["address"] = "127.0.0.1"
	}
	vpn["settings"] = settings
	// The engine trusts only its own list of authorities by default. Use the list of the
	// system, as versions before Xray 26.10 did.
	stream := maps.Clone(vpn["streamSettings"].(map[string]any))
	if tls, ok := stream["tlsSettings"].(map[string]any); ok {
		tls = maps.Clone(tls)
		tls["useSystemCA"] = true
		stream["tlsSettings"] = tls
	}
	vpn["streamSettings"] = stream
	cfg.Outbounds = []map[string]any{vpn}

	raw, err := cfg.JSON()
	if err != nil {
		return nil, err
	}
	var parsed conf.Config
	if err := json.Unmarshal(raw, &parsed); err != nil {
		return nil, err
	}
	if inbounds != "" {
		if err := json.Unmarshal([]byte(inbounds), &parsed.InboundConfigs); err != nil {
			return nil, err
		}
	}
	config, err := parsed.Build()
	if err != nil || !isVLESS {
		return config, err
	}
	message, err := config.Outbound[0].ProxySettings.GetInstance()
	if err != nil {
		return nil, err
	}
	outbound, ok := message.(*vless.Config)
	if !ok || outbound.Vnext == nil {
		return nil, errors.New("unexpected outbound")
	}
	outbound.Vnext.Address = xnet.NewIPOrDomain(xnet.ParseAddress(address))
	config.Outbound[0].ProxySettings = serial.ToTypedMessage(outbound)
	return config, nil
}
