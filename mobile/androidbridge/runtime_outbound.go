package androidbridge

import (
	"net"

	xnet "github.com/xtls/xray-core/common/net"

	"xraykeeper/internal/clientcfg"
)

// configureRuntimeOutbound changes a fresh outbound after import and identity
// calculation. The Android override preserves Vision on the wire and permits QUIC.
func configureRuntimeOutbound(cfg clientcfg.Config, ip net.IP, allowVisionUDP443 bool) int {
	outbound := cfg.Outbounds[0]
	remote := outbound["settings"].(map[string]any)
	remote["address"] = ip.String()
	if allowVisionUDP443 {
		stream := outbound["streamSettings"].(map[string]any)
		security := stream["security"]
		if stream["network"] == "tcp" && (security == "tls" || security == "reality") && remote["flow"] == "xtls-rprx-vision" {
			remote["flow"] = "xtls-rprx-vision-udp443"
		}
	}
	return remote["port"].(int)
}

// serverAddress is where the engine of a profile sends its traffic.
func serverAddress(item profile, ip net.IP, port int) xnet.Destination {
	if item.Transport == transportHysteria2 {
		return xnet.UDPDestination(xnet.IPAddress(ip), xnet.Port(port))
	}
	return xnet.TCPDestination(xnet.IPAddress(ip), xnet.Port(port))
}
