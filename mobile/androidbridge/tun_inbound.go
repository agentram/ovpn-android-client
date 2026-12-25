package androidbridge

import "strconv"

const mtu = 1280

// tunInboundJSON describes the packet inbound. Sniffing replaces an IP destination with the
// HTTP host, TLS server name or QUIC server name, so the server resolves the name itself.
// Without it a browser that picked an IPv6 address sends an IPv6 literal, which servers with
// IPv4-only egress drop after the local TCP handshake: the page fails with an empty response.
func tunInboundJSON() string {
	return `[{"port":0,"protocol":"tun","settings":{"name":"xraykeeper","mtu":` + strconv.Itoa(mtu) +
		`},"sniffing":{"enabled":true,"destOverride":["http","tls","quic"],"routeOnly":false}}]`
}
