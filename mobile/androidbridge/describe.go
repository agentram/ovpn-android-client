package androidbridge

import (
	"encoding/json"
	"net"
	"net/url"
	"regexp"
	"strconv"
	"strings"
)

// profileShape describes a profile for a support report without its server
// address, user ID, keys, server name or path.
type profileShape struct {
	Network         string `json:"network"`
	Security        string `json:"security"`
	VLESSEncryption bool   `json:"vlessEncryption"`
	Encryption      string `json:"encryption,omitempty"`
	Flow            string `json:"flow,omitempty"`
	Port            int    `json:"port,omitempty"`
	Fingerprint     string `json:"fingerprint,omitempty"`
	ALPN            string `json:"alpn,omitempty"`
	XHTTPMode       string `json:"xhttpMode,omitempty"`
	HostKind        string `json:"hostKind,omitempty"`
	ServerName      string `json:"serverName,omitempty"`
	Issue           string `json:"issue,omitempty"`
}

var shapeWord = regexp.MustCompile(`^[a-z0-9][a-z0-9-]{0,31}$`)

func shapeValue(value string, allowed ...string) string {
	if value == "" {
		return ""
	}
	for _, candidate := range allowed {
		if value == candidate {
			return value
		}
	}
	if len(allowed) == 0 && shapeWord.MatchString(value) {
		return value
	}
	return "other"
}

func describeLink(link string) profileShape {
	u, err := url.Parse(link)
	hysteria := err == nil && (u.Scheme == "hysteria2" || u.Scheme == "hy2")
	if err != nil || u.Scheme != "vless" && !hysteria || u.Host == "" {
		return profileShape{Issue: "invalid_profile"}
	}
	q := u.Query()
	if hysteria {
		// The link has no fields for what the scheme already says.
		q.Set("type", "hysteria2")
		q.Set("security", "tls")
	}
	shape := profileShape{
		Network:     shapeValue(q.Get("type"), "tcp", "xhttp", "ws", "grpc", "httpupgrade", "kcp", "raw", "hysteria2"),
		Security:    shapeValue(q.Get("security"), "tls", "reality", "none"),
		Flow:        shapeValue(q.Get("flow"), "xtls-rprx-vision", "xtls-rprx-vision-udp443"),
		Fingerprint: shapeValue(q.Get("fp")),
		XHTTPMode:   shapeValue(q.Get("mode"), "auto", "packet-up", "stream-up", "stream-one"),
	}
	if port, err := strconv.Atoi(u.Port()); err == nil && port > 0 && port < 65536 {
		shape.Port = port
	}
	if alpn := q.Get("alpn"); alpn != "" {
		var parts []string
		for _, part := range strings.Split(alpn, ",") {
			parts = append(parts, shapeValue(part, "h2", "http/1.1", "h3"))
		}
		shape.ALPN = strings.Join(parts, ",")
	}
	switch encryption := q.Get("encryption"); {
	case encryption == "" || encryption == "none":
		shape.Encryption = encryption
	default:
		shape.VLESSEncryption = true
		method, _, _ := strings.Cut(encryption, ".")
		shape.Encryption = shapeValue(method)
	}
	host := u.Hostname()
	switch ip := net.ParseIP(host); {
	case ip == nil:
		shape.HostKind = "domain"
	case ip.To4() != nil:
		shape.HostKind = "ipv4"
	default:
		shape.HostKind = "ipv6"
	}
	if shape.Security == "tls" || shape.Security == "reality" {
		switch sni := q.Get("sni"); {
		case sni == "":
			shape.ServerName = "none"
		case strings.EqualFold(sni, host):
			shape.ServerName = "same_as_server"
		default:
			shape.ServerName = "different"
		}
	}
	if item, _ := parseLink(link); item.Issue != "" {
		shape.Issue = item.Issue
	}
	return shape
}

// DescribeLink returns the redacted transport description of a profile link as JSON.
func DescribeLink(link string) string {
	data, err := json.Marshal(describeLink(link))
	if err != nil {
		return "{}"
	}
	return string(data)
}
