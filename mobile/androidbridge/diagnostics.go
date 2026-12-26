package androidbridge

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"regexp"
	"slices"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	xctx "github.com/xtls/xray-core/common/ctx"
	"github.com/xtls/xray-core/common/log"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/common/session"
)

// Bounds keep the report small enough to share from a phone.
const (
	maxDiagEvents      = 160
	maxDiagLogs        = 120
	maxDiagSessions    = 6
	maxDiagLogLine     = 320
	maxSiteConnections = 300
	maxSiteHosts       = 120
	maxCheckedProfiles = 16
	siteTraceLimit     = 10 * time.Minute
)

// diagnostics keeps bounded, redacted evidence about engine runs for the
// support report. It never stores profile links, payloads or URLs.
type diagnostics struct {
	mu            sync.Mutex
	now           func() time.Time
	redact        *redactor
	checked       []*redactor // The profiles of the last checks.
	events        []diagEvent
	droppedEvents int
	logs          []diagLog
	droppedLogs   int
	sessions      []*diagSession
	current       *diagSession
	nextSession   int
	active        map[uint32]*diagConn
	sites         *siteTrace
}

type diagEvent struct {
	At         time.Time `json:"atUtc"`
	Kind       string    `json:"kind"`
	Code       string    `json:"code,omitempty"`
	DurationMs *int64    `json:"durationMs,omitempty"`
	Session    int       `json:"session,omitempty"`
	Family     string    `json:"family,omitempty"`
}

type diagLog struct {
	At     time.Time `json:"atUtc"`
	Level  string    `json:"level"`
	Text   string    `json:"text"`
	Repeat int       `json:"repeat,omitempty"`
}

type diagSession struct {
	ID                int            `json:"id"`
	StartedAt         time.Time      `json:"startedAtUtc"`
	EndedAt           *time.Time     `json:"endedAtUtc,omitempty"`
	Profile           profileShape   `json:"profile"`
	EndpointFamily    string         `json:"endpointFamily,omitempty"`
	StartCode         string         `json:"startCode,omitempty"`
	StartMs           *int64         `json:"startMs,omitempty"`
	FirstResponseMs   *int64         `json:"firstResponseMs,omitempty"`
	BytesUp           int64          `json:"bytesUp"`
	BytesDown         int64          `json:"bytesDown"`
	Connections       int            `json:"connections"`
	OpenConnections   int            `json:"openConnections"`
	FailedConnections int            `json:"failedConnections"`
	ConnectionErrors  map[string]int `json:"connectionErrors"`
	CarrierDials      map[string]int `json:"carrierDials"`
	ProtectFailures   int            `json:"protectFailures"`
	firstDial         bool
}

type diagConn struct {
	id        uint32
	session   *diagSession
	trace     *siteTrace
	host      string
	port      int
	network   string
	start     time.Time
	up, down  atomic.Int64
	firstDown atomic.Int64
	err       string
}

type siteTrace struct {
	start        time.Time
	deadline     time.Time
	conns        []siteConn
	droppedConns int
	hosts        map[string]*siteHost
	order        []*siteHost
	droppedHosts int
}

type siteConn struct {
	Host            string `json:"host"`
	Port            int    `json:"port"`
	Network         string `json:"network"`
	AtMs            int64  `json:"atMs"`
	DurationMs      int64  `json:"durationMs"`
	FirstResponseMs *int64 `json:"firstResponseMs,omitempty"`
	BytesUp         int64  `json:"bytesUp"`
	BytesDown       int64  `json:"bytesDown"`
	Outcome         string `json:"outcome"`
}

type siteHost struct {
	Host              string         `json:"host"`
	Port              int            `json:"port"`
	Network           string         `json:"network"`
	Connections       int            `json:"connections"`
	Succeeded         int            `json:"succeeded"`
	Failed            int            `json:"failed"`
	Outcomes          map[string]int `json:"outcomes"`
	BytesUp           int64          `json:"bytesUp"`
	BytesDown         int64          `json:"bytesDown"`
	FastestResponseMs *int64         `json:"fastestResponseMs,omitempty"`
	SlowestResponseMs *int64         `json:"slowestResponseMs,omitempty"`
	FirstSeenMs       int64          `json:"firstSeenMs"`
}

var engineDiag = newDiagnostics(time.Now)

func newDiagnostics(now func() time.Time) *diagnostics {
	return &diagnostics{now: now, active: make(map[uint32]*diagConn)}
}

func millis(d time.Duration) *int64 {
	ms := d.Milliseconds()
	if ms < 0 {
		ms = 0
	}
	return &ms
}

func ipFamily(ip net.IP) string {
	switch {
	case ip == nil:
		return ""
	case ip.To4() != nil:
		return "ipv4"
	default:
		return "ipv6"
	}
}

// event appends a timeline row. The caller holds d.mu.
func (d *diagnostics) event(e diagEvent) {
	e.At = d.now().UTC()
	if d.current != nil && e.Session == 0 {
		e.Session = d.current.ID
	}
	if len(d.events) == maxDiagEvents {
		copy(d.events, d.events[1:])
		d.events = d.events[:maxDiagEvents-1]
		d.droppedEvents++
	}
	d.events = append(d.events, e)
}

// beginSession starts accounting for an engine run of link via endpoint.
func (d *diagnostics) beginSession(link string, endpoint net.IP) {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.finishSessionLocked()
	extra := []string{}
	if endpoint != nil {
		extra = append(extra, endpoint.String())
	}
	d.redact = newRedactor(link, extra...)
	d.nextSession++
	s := &diagSession{
		ID: d.nextSession, StartedAt: d.now().UTC(), Profile: describeLink(link),
		EndpointFamily: ipFamily(endpoint), ConnectionErrors: map[string]int{}, CarrierDials: map[string]int{},
	}
	if len(d.sessions) == maxDiagSessions {
		d.sessions = append(d.sessions[:0], d.sessions[1:]...)
	}
	d.sessions = append(d.sessions, s)
	d.current = s
	d.event(diagEvent{Kind: "session_start", Code: s.Profile.Network + "/" + s.Profile.Security, Family: s.EndpointFamily})
}

// startResult records how the engine start ended. code is a stable bridge code.
func (d *diagnostics) startResult(code string, duration time.Duration) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if code == "" {
		code = "ok"
	}
	if d.current != nil && d.current.StartCode == "" {
		d.current.StartCode = code
		d.current.StartMs = millis(duration)
	}
	d.event(diagEvent{Kind: "engine_start", Code: code, DurationMs: millis(duration)})
}

func (d *diagnostics) endSession() {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.finishSessionLocked()
}

func (d *diagnostics) finishSessionLocked() {
	s := d.current
	if s == nil {
		return
	}
	ended := d.now().UTC()
	s.EndedAt = &ended
	d.event(diagEvent{Kind: "session_end", Code: s.StartCode, DurationMs: millis(ended.Sub(s.StartedAt))})
	d.current = nil
}

// carrierCode classifies a dial to the VPN server.
func carrierCode(err error) string {
	var netErr net.Error
	switch {
	case err == nil:
		return "connected"
	case errors.Is(err, errBlockedSocket):
		return "socket_protection"
	case errors.Is(err, syscall.ECONNREFUSED):
		return "refused"
	case errors.Is(err, syscall.ENETUNREACH), errors.Is(err, syscall.EHOSTUNREACH):
		return "unreachable"
	case errors.Is(err, context.Canceled):
		return "canceled"
	case errors.As(err, &netErr) && netErr.Timeout():
		return "timeout"
	default:
		return "io"
	}
}

// carrierDial records a socket to the VPN server: a code of carrierCode, or "opened" for UDP.
func (d *diagnostics) carrierDial(code string, duration time.Duration, ip net.IP) {
	d.mu.Lock()
	defer d.mu.Unlock()
	s := d.current
	if s != nil {
		s.CarrierDials[code]++
	}
	// The first dial of a run and every failure go to the timeline; repeated
	// successful dials only increase the session counter.
	if (code != "connected" && code != "opened") || (s != nil && !s.firstDial) {
		if s != nil {
			s.firstDial = true
		}
		d.event(diagEvent{Kind: "carrier_dial", Code: code, DurationMs: millis(duration), Family: ipFamily(ip)})
	}
}

// hide removes the access data of a profile that is being checked from the log. The data stays
// hidden after the check, because a closed engine can still write a late message.
func (d *diagnostics) hide(r *redactor) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if len(d.checked) == maxCheckedProfiles {
		d.checked = slices.Delete(d.checked, 0, 1)
	}
	d.checked = append(d.checked, r)
}

// profileChecked adds the result of a check to the timeline of the report.
func (d *diagnostics) profileChecked(link, issue string, duration time.Duration, ip net.IP) {
	shape := describeLink(link)
	if issue == "" {
		issue = "ok"
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	d.event(diagEvent{Kind: "profile_check", Code: shape.Network + "/" + shape.Security + " " + issue,
		DurationMs: millis(duration), Family: ipFamily(ip)})
}

// checkIssue says why no page opened during a check.
func (d *diagnostics) checkIssue() string {
	d.mu.Lock()
	defer d.mu.Unlock()
	dials := d.current.CarrierDials
	switch {
	case dials["connected"] > 0, d.current.FirstResponseMs != nil:
		return "probe_failed"
	case d.current.ProtectFailures > 0:
		return "socket_protection"
	default:
		return "server_unreachable"
	}
}

func (d *diagnostics) protect(allowed bool) {
	if allowed {
		return
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.current != nil {
		d.current.ProtectFailures++
	}
	d.event(diagEvent{Kind: "protect", Code: "failed"})
}

// openConn starts accounting for one proxied connection.
func (d *diagnostics) openConn(ctx context.Context) *diagConn {
	c := &diagConn{id: uint32(xctx.IDFromContext(ctx)), start: d.now()}
	if outbounds := session.OutboundsFromContext(ctx); len(outbounds) > 0 {
		ob := outbounds[len(outbounds)-1]
		target := ob.Target
		// With route-only sniffing the name is kept beside the IP destination.
		if ob.RouteTarget.IsValid() && ob.RouteTarget.Address.Family().IsDomain() {
			target = ob.RouteTarget
		}
		if target.IsValid() {
			c.host = target.Address.String()
			c.port = int(target.Port)
			c.network = target.Network.SystemString()
		}
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	c.host = d.redact.siteHost(c.host)
	c.session = d.current
	if c.session != nil {
		c.session.Connections++
		c.session.OpenConnections++
	}
	if c.id != 0 {
		d.active[c.id] = c
	}
	if t := d.sites; t != nil && c.start.Before(t.deadline) {
		c.trace = t
	}
	return c
}

func (d *diagnostics) firstResponse(c *diagConn) {
	if !c.firstDown.CompareAndSwap(0, int64(d.now().Sub(c.start))+1) {
		return
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	if s := c.session; s != nil && s.FirstResponseMs == nil {
		s.FirstResponseMs = millis(d.now().Sub(s.StartedAt))
		d.event(diagEvent{Kind: "first_response", Session: s.ID, DurationMs: s.FirstResponseMs})
	}
}

func (c *diagConn) outcome() string {
	switch {
	case c.err != "":
		return c.err
	case c.down.Load() > 0:
		return "ok"
	case c.up.Load() > 0:
		return "no_response"
	default:
		return "closed"
	}
}

func (c *diagConn) firstResponseMs() *int64 {
	if v := c.firstDown.Load(); v > 0 {
		return millis(time.Duration(v - 1))
	}
	return nil
}

func (d *diagnostics) closeConn(c *diagConn) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.active[c.id] == c {
		delete(d.active, c.id)
	}
	outcome := c.outcome()
	if s := c.session; s != nil {
		s.OpenConnections--
		s.BytesUp += c.up.Load()
		s.BytesDown += c.down.Load()
		if outcome != "ok" && outcome != "closed" {
			s.FailedConnections++
			s.ConnectionErrors[outcome]++
		}
	}
	if c.trace != nil {
		c.trace.add(c, outcome, d.now())
	}
}

func (t *siteTrace) add(c *diagConn, outcome string, now time.Time) {
	row := siteConn{
		Host: c.host, Port: c.port, Network: c.network, AtMs: max(c.start.Sub(t.start).Milliseconds(), 0),
		DurationMs: now.Sub(c.start).Milliseconds(), FirstResponseMs: c.firstResponseMs(),
		BytesUp: c.up.Load(), BytesDown: c.down.Load(), Outcome: outcome,
	}
	if len(t.conns) < maxSiteConnections {
		t.conns = append(t.conns, row)
	} else {
		t.droppedConns++
	}
	key := row.Network + "|" + row.Host + "|" + strconv.Itoa(row.Port)
	h := t.hosts[key]
	if h == nil {
		if len(t.order) == maxSiteHosts {
			t.droppedHosts++
			return
		}
		h = &siteHost{Host: row.Host, Port: row.Port, Network: row.Network, Outcomes: map[string]int{}, FirstSeenMs: row.AtMs}
		t.hosts[key] = h
		t.order = append(t.order, h)
	}
	h.Connections++
	h.Outcomes[outcome]++
	switch outcome {
	case "ok":
		h.Succeeded++
	case "closed", "open":
	default:
		h.Failed++
	}
	h.BytesUp += row.BytesUp
	h.BytesDown += row.BytesDown
	if ms := row.FirstResponseMs; ms != nil {
		if h.FastestResponseMs == nil || *ms < *h.FastestResponseMs {
			h.FastestResponseMs = ptr(*ms)
		}
		if h.SlowestResponseMs == nil || *ms > *h.SlowestResponseMs {
			h.SlowestResponseMs = ptr(*ms)
		}
	}
}

func ptr(v int64) *int64 { return &v }

var logConnID = regexp.MustCompile(`^\[(\d{1,10})\] `)

// connectionError maps an engine failure message to a stable code.
func connectionError(text string) string {
	t := strings.ToLower(text)
	switch {
	case strings.Contains(t, "outbound socket blocked"):
		return "socket_protection"
	case strings.Contains(t, "auth failed"):
		return "auth"
	case strings.Contains(t, "timeout"), strings.Contains(t, "deadline exceeded"):
		return "timeout"
	case strings.Contains(t, "connection refused"):
		return "refused"
	case strings.Contains(t, "connection reset"), strings.Contains(t, "broken pipe"):
		return "reset"
	case strings.Contains(t, "no route to host"), strings.Contains(t, "network is unreachable"):
		return "unreachable"
	case strings.Contains(t, "reality"):
		return "reality"
	case strings.Contains(t, "x509"), strings.Contains(t, "certificate"), strings.Contains(t, "tls"), strings.Contains(t, "handshake"):
		return "tls"
	case strings.Contains(t, "failed to find an available destination"), strings.Contains(t, "dial"):
		return "dial"
	case strings.Contains(t, "decode response header"), strings.Contains(t, "invalid response"):
		return "bad_response"
	case strings.Contains(t, "eof"):
		return "eof"
	default:
		return "error"
	}
}

// Handle implements the Xray log handler. Only warnings, errors and failed
// connections are kept, after redaction.
func (d *diagnostics) Handle(msg log.Message) {
	m, ok := msg.(*log.GeneralMessage)
	if !ok || m.Severity == log.Severity_Debug || m.Severity == log.Severity_Unknown {
		return
	}
	text := serial.ToString(m.Content)
	failure := strings.Contains(text, "failed to process outbound traffic")
	if m.Severity == log.Severity_Info && !failure {
		return
	}
	var id uint32
	if match := logConnID.FindStringSubmatch(text); match != nil {
		var n uint64
		for _, c := range match[1] {
			n = n*10 + uint64(c-'0')
		}
		if n <= 1<<32-1 {
			id = uint32(n)
		}
		text = text[len(match[0]):]
	}
	level := strings.ToLower(m.Severity.String())
	d.mu.Lock()
	defer d.mu.Unlock()
	if c := d.active[id]; id != 0 && c != nil && c.err == "" && failure {
		c.err = connectionError(text)
	}
	text = d.redact.text(text)
	for _, r := range d.checked {
		text = r.text(text)
	}
	if len(text) > maxDiagLogLine {
		text = text[:maxDiagLogLine] + "…"
	}
	if n := len(d.logs); n > 0 && d.logs[n-1].Text == text && d.logs[n-1].Level == level {
		d.logs[n-1].Repeat++
		d.logs[n-1].At = d.now().UTC()
		return
	}
	if len(d.logs) == maxDiagLogs {
		copy(d.logs, d.logs[1:])
		d.logs = d.logs[:maxDiagLogs-1]
		d.droppedLogs++
	}
	d.logs = append(d.logs, diagLog{At: d.now().UTC(), Level: level, Text: text})
}

func (d *diagnostics) startSites() bool {
	d.mu.Lock()
	defer d.mu.Unlock()
	now := d.now()
	if d.sites != nil && now.Before(d.sites.deadline) {
		return false
	}
	d.sites = &siteTrace{start: now, deadline: now.Add(siteTraceLimit), hosts: map[string]*siteHost{}}
	return true
}

type siteReport struct {
	StartedAt    time.Time   `json:"startedAtUtc"`
	DurationMs   int64       `json:"durationMs"`
	Hosts        []*siteHost `json:"hosts"`
	Connections  []siteConn  `json:"connections"`
	DroppedConns int         `json:"droppedConnections"`
	DroppedHosts int         `json:"droppedHosts"`
}

func (d *diagnostics) finishSites() string {
	d.mu.Lock()
	t := d.sites
	d.sites = nil
	if t == nil {
		d.mu.Unlock()
		return ""
	}
	now := d.now()
	// Report connections still open at the end of the recording.
	for _, c := range d.active {
		if c.trace == t {
			t.add(c, "open", now)
			c.trace = nil
		}
	}
	d.mu.Unlock()
	sort.SliceStable(t.conns, func(i, j int) bool { return t.conns[i].AtMs < t.conns[j].AtMs })
	end := now
	if end.After(t.deadline) {
		end = t.deadline
	}
	report := siteReport{StartedAt: t.start.UTC(), DurationMs: end.Sub(t.start).Milliseconds(), Hosts: t.order,
		Connections: t.conns, DroppedConns: t.droppedConns, DroppedHosts: t.droppedHosts}
	if report.Hosts == nil {
		report.Hosts = []*siteHost{}
	}
	if report.Connections == nil {
		report.Connections = []siteConn{}
	}
	data, err := json.Marshal(report)
	if err != nil {
		return ""
	}
	return string(data)
}

type diagSnapshot struct {
	SchemaVersion int           `json:"schemaVersion"`
	Running       bool          `json:"running"`
	Sessions      []diagSession `json:"sessions"`
	Timeline      []diagEvent   `json:"timeline"`
	DroppedEvents int           `json:"droppedEvents"`
	Log           []diagLog     `json:"log"`
	DroppedLogs   int           `json:"droppedLogLines"`
}

func (d *diagnostics) snapshot() string {
	d.mu.Lock()
	defer d.mu.Unlock()
	r := diagSnapshot{SchemaVersion: 1, Running: d.current != nil, Timeline: append([]diagEvent{}, d.events...),
		DroppedEvents: d.droppedEvents, Log: append([]diagLog{}, d.logs...), DroppedLogs: d.droppedLogs,
		Sessions: make([]diagSession, 0, len(d.sessions))}
	for _, s := range d.sessions {
		copied := *s
		copied.ConnectionErrors = make(map[string]int, len(s.ConnectionErrors))
		for k, v := range s.ConnectionErrors {
			copied.ConnectionErrors[k] = v
		}
		copied.CarrierDials = make(map[string]int, len(s.CarrierDials))
		for k, v := range s.CarrierDials {
			copied.CarrierDials[k] = v
		}
		// Include traffic of connections that are still open.
		for _, c := range d.active {
			if c.session == s {
				copied.BytesUp += c.up.Load()
				copied.BytesDown += c.down.Load()
			}
		}
		r.Sessions = append(r.Sessions, copied)
	}
	data, err := json.Marshal(r)
	if err != nil {
		return ""
	}
	return string(data)
}

// EngineDiagnostics returns bounded, redacted engine evidence as JSON: recent
// runs with traffic totals, a connection timeline and recent engine warnings.
func EngineDiagnostics() string { return engineDiag.snapshot() }

// StartSiteTrace begins recording destination names, ports and outcomes of
// new connections. It records no addresses of the VPN server, URLs or payloads.
func StartSiteTrace() bool { return engineDiag.startSites() }

// FinishSiteTrace stops the site recording and returns it as JSON, or an
// empty string when no recording was active.
func FinishSiteTrace() string { return engineDiag.finishSites() }
