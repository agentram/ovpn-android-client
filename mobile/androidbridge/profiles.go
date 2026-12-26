// Package androidbridge implements XrayKeeper Tunnel's gomobile binding.
package androidbridge

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"maps"
	"net"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/google/uuid"

	"xraykeeper/internal/clientcfg"
)

const (
	maxImportBytes = 1 << 20
	maxProfiles    = 256
	maxLinkBytes   = 8192

	transportXHTTPReality = "xhttp-reality"
	transportHysteria2    = "hysteria2"
)

var linkScheme = regexp.MustCompile(`^([A-Za-z][A-Za-z0-9+.-]{0,31})://`)

type profile struct {
	ID        string `json:"id,omitempty"`
	Name      string `json:"name"`
	Host      string `json:"host"`
	Transport string `json:"transport"`
	Link      string `json:"link,omitempty"`
	Issue     string `json:"issue,omitempty"`
}

type inspection struct {
	Profiles []profile `json:"profiles,omitempty"`
	Issue    string    `json:"issue,omitempty"`
}

// Inspect returns machine-readable display metadata and accepted links for local
// encrypted storage. The returned value contains credentials and must stay local.
func Inspect(input string) string {
	result, _ := json.Marshal(inspect(input))
	return string(result)
}

func inspect(input string) inspection {
	if len(input) > maxImportBytes {
		return inspection{Issue: "too_large"}
	}
	input = strings.TrimSpace(strings.TrimPrefix(input, "\uFEFF"))
	if !strings.Contains(input, "://") {
		decoded, err := base64.StdEncoding.DecodeString(input)
		if err != nil {
			decoded, err = base64.RawStdEncoding.DecodeString(input)
		}
		if err != nil {
			return inspection{Issue: "invalid_import"}
		}
		input = strings.TrimPrefix(string(decoded), "\uFEFF")
	}

	var result inspection
	seen := make(map[string]bool)
	count := 0
	for line := range strings.SplitSeq(input, "\n") {
		link := strings.TrimSpace(line)
		if link == "" {
			continue
		}
		count++
		if count > maxProfiles {
			return inspection{Issue: "too_many"}
		}
		item, _ := parseLink(link)
		if item.Issue == "invalid_profile" {
			return inspection{Issue: item.Issue}
		}
		if item.ID != "" {
			if seen[item.ID] {
				continue
			}
			seen[item.ID] = true
		}
		result.Profiles = append(result.Profiles, item)
	}
	if count == 0 {
		return inspection{Issue: "invalid_import"}
	}
	return result
}

func parseLink(link string) (profile, clientcfg.Config) {
	invalid := profile{Issue: "invalid_profile"}
	scheme := ""
	if match := linkScheme.FindStringSubmatch(link); match != nil {
		scheme = strings.ToLower(match[1])
	}
	switch scheme {
	case "vless":
	case "hysteria2", "hy2":
		return parseHysteria2(link)
	case "":
		return invalid, clientcfg.Config{}
	default:
		return otherProfile(scheme, link), clientcfg.Config{}
	}
	if !cleanLink(link) {
		return invalid, clientcfg.Config{}
	}
	u, err := url.Parse(link)
	if err != nil || u.User == nil || u.Path != "" || !validHost(u.Hostname()) {
		return invalid, clientcfg.Config{}
	}
	if _, set := u.User.Password(); set {
		return invalid, clientcfg.Config{}
	}
	id, err := uuid.Parse(u.User.Username())
	if err != nil || id == uuid.Nil {
		return invalid, clientcfg.Config{}
	}
	q, ok := linkQuery(u)
	if !ok {
		return invalid, clientcfg.Config{}
	}
	network, security := q.Get("type"), q.Get("security")
	if network == "" || security == "" || q.Get("encryption") == "" {
		return invalid, clientcfg.Config{}
	}
	item := linkProfile(u)
	switch network {
	case "xhttp":
		// XrayKeeper serves XHTTP behind REALITY, with VLESS Encryption or, as a fallback for
		// networks that block other profiles, without any encryption.
		switch {
		case !supportedXHTTP(q):
			item.Issue = "unsupported_profile"
		case security == "reality":
			item.Transport = transportXHTTPReality
		default:
			item.Transport = "xhttp"
		}
	case "tcp":
		if security != "tls" && security != "reality" || q.Get("encryption") != "none" ||
			q.Get("flow") != "xtls-rprx-vision" || (q.Get("headerType") != "" && q.Get("headerType") != "none") {
			item.Issue = "unsupported_profile"
		} else {
			item.Transport = security
		}
	default:
		item.Issue = "unsupported_profile"
	}
	// Validate even the unsupported XrayKeeper transport variants before accepting a
	// subscription update. A broken URI must not replace a previous snapshot.
	u.User = url.User(id.String())
	u.Host = net.JoinHostPort(strings.ToLower(u.Hostname()), u.Port())
	if network == "tcp" || network == "xhttp" {
		if security == "tls" || security == "reality" {
			if !validHost(q.Get("sni")) || net.ParseIP(q.Get("sni")) != nil {
				return invalid, clientcfg.Config{}
			}
			q.Set("sni", strings.ToLower(q.Get("sni")))
		}
	}
	u.RawQuery = q.Encode()
	if item.Issue != "" {
		if network == "xhttp" {
			if _, err := clientcfg.FromLink(u.String()); err != nil {
				return invalid, clientcfg.Config{}
			}
		}
		if port, err := strconv.ParseUint(u.Port(), 10, 16); err != nil || port == 0 {
			return invalid, clientcfg.Config{}
		}
		return item, clientcfg.Config{}
	}

	for key := range q {
		switch key {
		case "type", "security", "encryption", "flow", "headerType", "sni", "fp":
		case "path", "mode":
			if network != "xhttp" {
				item.Issue = "unsupported_profile"
			}
		case "alpn":
			if security != "tls" {
				item.Issue = "unsupported_profile"
			}
		case "pbk", "sid", "spx":
			if security != "reality" {
				item.Issue = "unsupported_profile"
			}
		case "support-x25519mlkem768":
			// Core 1.22.0 and later mark REALITY links this way for Mihomo. Xray sends the
			// post-quantum key by itself, so the mark changes nothing here.
			if value := q.Get(key); security != "reality" || value != "true" && value != "false" {
				item.Issue = "unsupported_profile"
			}
		default:
			item.Issue = "unsupported_profile"
		}
	}

	cfg, err := clientcfg.FromLink(u.String())
	if err != nil {
		return invalid, clientcfg.Config{}
	}
	cfg.Remarks = ""
	if _, err := buildEngineConfig(cfg, ""); err != nil {
		return invalid, clientcfg.Config{}
	}
	if item.Issue != "" {
		return item, clientcfg.Config{}
	}
	if item.ID, err = profileID(cfg); err != nil {
		return invalid, clientcfg.Config{}
	}
	item.Link = link
	return item, cfg
}

func cleanLink(link string) bool {
	return len(link) <= maxLinkBytes && utf8.ValidString(link) && !strings.ContainsFunc(link, unicode.IsSpace)
}

func linkProfile(u *url.URL) profile {
	item := profile{Name: displayName(u.Fragment), Host: u.Hostname(), Transport: "unsupported"}
	if item.Name == "" {
		item.Name = item.Host
	}
	return item
}

// otherProfile is a row of a type that only other apps know. It is skipped and the rest is kept.
func otherProfile(scheme, link string) profile {
	_, label, _ := strings.Cut(link, "#")
	if decoded, err := url.PathUnescape(label); err == nil {
		label = decoded
	}
	item := profile{Name: displayName(label), Transport: "unsupported", Issue: "unsupported_profile"}
	if item.Name == "" {
		item.Name = scheme
	}
	return item
}

// linkQuery reads the parameters of a link, each of them given once.
func linkQuery(u *url.URL) (url.Values, bool) {
	q, err := url.ParseQuery(u.RawQuery)
	if err != nil {
		return nil, false
	}
	for _, values := range q {
		if len(values) != 1 || strings.ContainsFunc(values[0], unicode.IsControl) {
			return nil, false
		}
	}
	return q, true
}

// hasUUID reports whether the user part of a link is a UUID, also when the rest is broken.
func hasUUID(link string) bool {
	_, rest, _ := strings.Cut(link, "://")
	if end := strings.IndexAny(rest, "/?#"); end >= 0 {
		rest = rest[:end]
	}
	user, _, found := strings.Cut(rest, "@")
	return found && len(user) == 36 && uuid.Validate(user) == nil
}

// parseHysteria2 accepts the links that XrayKeeper makes: the user is a UUID and there are no
// other parameters than the name of the server and the protocol. Links with a password,
// obfuscation or an unchecked certificate come from another server and are skipped.
func parseHysteria2(link string) (profile, clientcfg.Config) {
	invalid := profile{Issue: "invalid_profile"}
	u, err := url.Parse(link)
	// Other servers write a list of ports into the address, which does not parse.
	if !hasUUID(link) || err != nil {
		return otherProfile(transportHysteria2, link), clientcfg.Config{}
	}
	for key := range u.Query() {
		if key != "sni" && key != "alpn" {
			return otherProfile(transportHysteria2, link), clientcfg.Config{}
		}
	}
	if !cleanLink(link) || u.Path != "" && u.Path != "/" || !validHost(u.Hostname()) {
		return invalid, clientcfg.Config{}
	}
	port, err := strconv.ParseUint(u.Port(), 10, 16)
	if err != nil || port == 0 {
		return invalid, clientcfg.Config{}
	}
	q, ok := linkQuery(u)
	if !ok {
		return invalid, clientcfg.Config{}
	}
	item := linkProfile(u)
	item.Issue = "unsupported_profile"
	id, err := uuid.Parse(u.User.Username())
	if err != nil || id == uuid.Nil || q.Get("alpn") != "h3" || !q.Has("sni") {
		return item, clientcfg.Config{}
	}
	if !validHost(q.Get("sni")) || net.ParseIP(q.Get("sni")) != nil {
		return invalid, clientcfg.Config{}
	}
	q.Set("sni", strings.ToLower(q.Get("sni")))
	canonical := url.URL{Scheme: "hysteria2", User: url.User(id.String()), Path: "/", RawQuery: q.Encode(),
		Host: net.JoinHostPort(strings.ToLower(u.Hostname()), strconv.FormatUint(port, 10))}
	cfg, err := clientcfg.FromLink(canonical.String())
	if err != nil {
		// This Core does not know the profile yet.
		return item, clientcfg.Config{}
	}
	if _, err := buildEngineConfig(cfg, ""); err != nil {
		return invalid, clientcfg.Config{}
	}
	// Saved profiles are found by this ID, so it does not follow the engine configuration.
	key := sha256.Sum256([]byte(canonical.String()))
	item.ID, item.Transport, item.Issue, item.Link = hex.EncodeToString(key[:]), transportHysteria2, "", link
	return item, cfg
}

// profileID identifies the connection settings of a profile. Apps store it with the
// saved profiles and the selected one, so it must not follow the format of the engine
// configuration: it is still taken from the nested form that Core used before 1.22.0.
func profileID(cfg clientcfg.Config) (string, error) {
	outbound := maps.Clone(cfg.Outbounds[0])
	flat := outbound["settings"].(map[string]any)
	user := map[string]any{"id": flat["id"], "encryption": flat["encryption"]}
	if flow, ok := flat["flow"]; ok {
		user["flow"] = flow
	}
	outbound["settings"] = map[string]any{"vnext": []any{map[string]any{
		"address": flat["address"], "port": flat["port"], "users": []any{user},
	}}}
	cfg.Outbounds = []map[string]any{outbound}
	raw, err := cfg.JSON()
	if err != nil {
		return "", err
	}
	key := sha256.Sum256(raw)
	return hex.EncodeToString(key[:]), nil
}

var xhttpModes = map[string]bool{"": true, "auto": true, "packet-up": true, "stream-up": true, "stream-one": true}

func supportedXHTTP(q url.Values) bool {
	security := q.Get("security")
	if security != "none" && security != "reality" || !xhttpModes[q.Get("mode")] || !strings.HasPrefix(q.Get("path"), "/") ||
		(q.Get("headerType") != "" && q.Get("headerType") != "none") {
		return false
	}
	switch encryption, flow := q.Get("encryption"), q.Get("flow"); {
	case security == "reality":
		return encryption == "none" && flow == ""
	case encryption == "none":
		return flow == ""
	case strings.HasPrefix(encryption, "mlkem768x25519plus."):
		return flow == "" || flow == "xtls-rprx-vision"
	default:
		return false
	}
}

func displayName(raw string) string {
	var b strings.Builder
	for _, r := range raw {
		if b.Len() >= 120 {
			break
		}
		if !unicode.IsControl(r) && !unicode.Is(unicode.Cf, r) {
			b.WriteRune(r)
		}
	}
	return strings.TrimSpace(b.String())
}

func validHost(host string) bool {
	if ip := net.ParseIP(host); ip != nil {
		return !ip.IsUnspecified() && !ip.IsMulticast() && !ip.IsLinkLocalUnicast()
	}
	if len(host) > 253 || strings.HasSuffix(host, ".") {
		return false
	}
	for part := range strings.SplitSeq(host, ".") {
		if len(part) < 1 || len(part) > 63 || part[0] == '-' || part[len(part)-1] == '-' {
			return false
		}
		for _, r := range part {
			switch {
			case r >= 'a' && r <= 'z', r >= 'A' && r <= 'Z', r >= '0' && r <= '9', r == '-':
			default:
				return false
			}
		}
	}
	return true
}
