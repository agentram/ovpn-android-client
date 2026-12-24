package androidbridge

import (
	"net"
	"net/url"
	"regexp"
	"sort"
	"strings"
)

// redactor removes credentials and addresses from engine text before it
// leaves the bridge. Known secrets are replaced first, then generic shapes.
type redactor struct {
	secrets []redactSecret
}

type redactSecret struct {
	pattern     *regexp.Regexp
	replacement string
}

var (
	redactURL       = regexp.MustCompile(`[A-Za-z][A-Za-z0-9+.-]*://[^\s"'<>]+`)
	redactUUID      = regexp.MustCompile(`(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b`)
	redactIPv6Shape = regexp.MustCompile(`\[?[0-9A-Fa-f]*:[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*(?:%[0-9A-Za-z]+)?\]?`)
	redactIPv4      = regexp.MustCompile(`\b(?:25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])(?:\.(?:25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])){3}\b`)
	redactToken     = regexp.MustCompile(`[A-Za-z0-9+/_=-]{20,}`)
)

// Query keys whose values describe the transport and never carry secrets.
var safeLinkKeys = map[string]bool{
	"type": true, "security": true, "flow": true, "fp": true, "mode": true,
	"headerType": true, "alpn": true, "support-x25519mlkem768": true,
}

// newRedactor collects the credentials of a profile link plus extra values,
// such as the resolved endpoint address, that must never be reported.
func newRedactor(link string, extra ...string) *redactor {
	r := &redactor{}
	values := map[string]string{}
	add := func(value, replacement string) {
		value = strings.TrimSpace(value)
		if len(value) < 4 || value == "none" {
			return
		}
		if _, ok := values[value]; !ok {
			values[value] = replacement
		}
	}
	for _, value := range extra {
		add(value, "<server>")
		add(strings.Trim(value, "[]"), "<server>")
	}
	if u, err := url.Parse(link); err == nil && u.Host != "" {
		add(u.Hostname(), "<server>")
		if u.User != nil {
			add(u.User.Username(), "<redacted>")
		}
		for key, list := range u.Query() {
			if safeLinkKeys[key] {
				continue
			}
			for _, value := range list {
				add(value, "<redacted>")
				// Encryption values end with key material after the method name.
				if i := strings.LastIndexByte(value, '.'); key == "encryption" && i >= 0 {
					add(value[i+1:], "<redacted>")
				}
			}
		}
	}
	keys := make([]string, 0, len(values))
	for value := range values {
		keys = append(keys, value)
	}
	// Replace longer values first, so a host inside a longer secret is not split.
	sort.Slice(keys, func(i, j int) bool {
		if len(keys[i]) != len(keys[j]) {
			return len(keys[i]) > len(keys[j])
		}
		return keys[i] < keys[j]
	})
	for _, value := range keys {
		r.secrets = append(r.secrets, redactSecret{regexp.MustCompile(`(?i)` + regexp.QuoteMeta(value)), values[value]})
	}
	return r
}

// text returns s with known secrets, URLs, UUIDs, IP addresses and long tokens removed.
func (r *redactor) text(s string) string {
	if r != nil {
		for _, secret := range r.secrets {
			s = secret.pattern.ReplaceAllLiteralString(s, secret.replacement)
		}
	}
	s = redactURL.ReplaceAllLiteralString(s, "<url>")
	s = redactUUID.ReplaceAllLiteralString(s, "<uuid>")
	s = redactIPv6Shape.ReplaceAllStringFunc(s, func(match string) string {
		candidate := strings.Trim(match, "[]")
		if i := strings.IndexByte(candidate, '%'); i >= 0 {
			candidate = candidate[:i]
		}
		if ip := net.ParseIP(candidate); ip != nil && strings.Contains(candidate, ":") {
			return "<ipv6>"
		}
		return match
	})
	s = redactIPv4.ReplaceAllLiteralString(s, "<ipv4>")
	return redactToken.ReplaceAllStringFunc(s, func(match string) string {
		if looksLikeToken(match) {
			return "<redacted>"
		}
		return match
	})
}

// looksLikeToken separates key material from ordinary words and host labels.
func looksLikeToken(s string) bool {
	if len(s) >= 32 {
		return true
	}
	var digit, upper, lower bool
	for _, c := range s {
		switch {
		case c >= '0' && c <= '9':
			digit = true
		case c >= 'A' && c <= 'Z':
			upper = true
		case c >= 'a' && c <= 'z':
			lower = true
		}
	}
	return digit && upper && lower
}

// siteHost returns a destination host safe for a report: a lowercase DNS name
// or an IP literal, never the VPN server itself.
func (r *redactor) siteHost(host string) string {
	host = strings.ToLower(strings.Trim(host, "[]"))
	if host == "" || len(host) > 253 {
		return "<invalid>"
	}
	if ip := net.ParseIP(host); ip != nil {
		host = ip.String()
	} else {
		for _, c := range host {
			if !(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '.' || c == '-' || c == '_') {
				return "<invalid>"
			}
		}
	}
	if r != nil {
		for _, secret := range r.secrets {
			if secret.replacement == "<server>" && secret.pattern.MatchString(host) &&
				len(secret.pattern.FindString(host)) == len(host) {
				return "<server>"
			}
		}
	}
	return host
}
