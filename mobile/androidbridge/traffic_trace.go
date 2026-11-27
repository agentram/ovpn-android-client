package androidbridge

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/json"
	"sync"
	"sync/atomic"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

const (
	traceDuration  = 10 * time.Minute
	maxTraceFlows  = 12
	maxTraceBatch  = 64
	maxTraceErrors = 12
)

type traceTap struct {
	session atomic.Pointer[trafficTrace]
}

type trafficTrace struct {
	mu                sync.Mutex
	start             time.Time
	deadline          time.Time
	stopped           atomic.Bool
	key               [32]byte
	flows             map[[32]byte]*traceFlow
	order             []*traceFlow
	seen              uint64
	seenIPv6          uint64
	nextFlow          int
	evictedFlows      uint32
	limited           bool
	droppedPackets    uint32
	uninspectedWrites uint32
	droppedClosures   uint32
	droppedDialErrors uint32
	closures          []traceEvent
	dialErrors        []traceEvent
	dial              [dialOutcomeCount]uint16
}

type tracePacket struct {
	key      [32]byte
	family   byte
	protocol byte
	up       bool
	flags    byte
	data     bool
}

type traceFlow struct {
	id         int
	packet     tracePacket
	directions [2]traceDirection
}

type traceDirection struct {
	packets uint64
	// Each timestamp is milliseconds since start plus one. Zero means absent.
	first, last int64
	marks       [5]int64
}

type traceDialOutcome int

const (
	traceDialConnected traceDialOutcome = iota
	traceDialProtect
	traceDialTimeout
	traceDialRefused
	traceDialError
	dialOutcomeCount
)

func newTrafficTrace(now time.Time) *trafficTrace {
	t := &trafficTrace{start: now, deadline: now.Add(traceDuration), flows: make(map[[32]byte]*traceFlow)}
	rand.Read(t.key[:])
	return t
}

func (t *trafficTrace) active(now time.Time) bool {
	return !t.stopped.Load() && now.Before(t.deadline)
}

// readTraceHeader copies only the fixed header bytes requested by the caller.
// PacketBuffer may split these bytes across several views.
func readTraceHeader(slices [][]byte, offset int, dst []byte) bool {
	for _, part := range slices {
		if offset >= len(part) {
			offset -= len(part)
			continue
		}
		dst = dst[copy(dst, part[offset:]):]
		if len(dst) == 0 {
			return true
		}
		offset = 0
	}
	return false
}

// classify uses IP and transport headers only. Fragments and IPv6 extension
// headers are outside this diagnostic's scope. No address is retained.
func (t *trafficTrace) classify(pkt *stack.PacketBuffer, up bool) (tracePacket, bool) {
	var result tracePacket
	result.up = up
	if pkt.Size() < 20 {
		return result, false
	}
	slices := pkt.AsSlices()
	var ip [40]byte
	if !readTraceHeader(slices, 0, ip[:20]) {
		return result, false
	}
	var src, dst []byte
	var offset, size int
	result.family = ip[0] >> 4
	switch result.family {
	case 4:
		if binary.BigEndian.Uint16(ip[6:8])&0x3fff != 0 {
			return result, false
		}
		offset = int(ip[0]&15) * 4
		size = int(binary.BigEndian.Uint16(ip[2:4]))
		src, dst = ip[12:16], ip[16:20]
		result.protocol = ip[9]
	case 6:
		if !readTraceHeader(slices, 20, ip[20:]) {
			return result, false
		}
		offset = 40
		size = offset + int(binary.BigEndian.Uint16(ip[4:6]))
		src, dst = ip[8:24], ip[24:40]
		result.protocol = ip[6]
	default:
		return result, false
	}
	if offset < 20 || size < offset || size > pkt.Size() {
		return result, false
	}
	var transport [20]byte
	switch result.protocol {
	case 6:
		if size-offset < len(transport) || !readTraceHeader(slices, offset, transport[:]) {
			return result, false
		}
		headerSize := int(transport[12]>>4) * 4
		if headerSize < 20 || headerSize > size-offset {
			return result, false
		}
		result.flags = transport[13]
		result.data = size-offset > headerSize
	case 17:
		if size-offset < 8 || !readTraceHeader(slices, offset, transport[:8]) {
			return result, false
		}
		length := int(binary.BigEndian.Uint16(transport[4:6]))
		if length < 8 || length > size-offset {
			return result, false
		}
	default:
		return result, false
	}
	service, client := transport[2:4], transport[0:2]
	if !up {
		src, dst = dst, src
		service, client = client, service
	}
	port := binary.BigEndian.Uint16(service)
	if port != 443 && (port != 80 || result.protocol != 6) {
		return result, false
	}
	mac := hmac.New(sha256.New, t.key[:])
	mac.Write([]byte{result.family, result.protocol})
	mac.Write(src)
	mac.Write(dst)
	mac.Write(client)
	mac.Write(service)
	mac.Sum(result.key[:0])
	return result, true
}

func (t *trafficTrace) record(p tracePacket, now time.Time) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if !t.active(now) {
		return
	}
	t.seen++
	if p.family == 6 {
		t.seenIPv6++
	}

	flow := t.flows[p.key]
	syn := p.up && p.protocol == 6 && p.flags&0x12 == 0x02
	if flow == nil {
		if len(t.order) == maxTraceFlows {
			// A new connection can displace old details. A packet from an old
			// TCP connection must not displace the newly opened connection.
			if p.protocol == 6 && !syn {
				t.limited = true
				t.droppedPackets++
				return
			}
			delete(t.flows, t.order[0].packet.key)
			t.order = t.order[1:]
			t.evictedFlows++
		}
		t.nextFlow++
		flow = &traceFlow{id: t.nextFlow, packet: p}
		t.flows[p.key] = flow
		t.order = append(t.order, flow)
	}
	if !p.up && p.protocol == 6 && p.flags&0x05 != 0 && !p.data &&
		flow.directions[0].marks[0] != 0 && flow.directions[1].marks[4] == 0 {
		t.recordClosure(p, flow, now)
	}
	direction := &flow.directions[1]
	if p.up {
		direction = &flow.directions[0]
	}
	direction.packets++
	stamp := now.Sub(t.start).Milliseconds() + 1
	if direction.first == 0 || stamp < direction.first {
		direction.first = stamp
	}
	direction.last = max(direction.last, stamp)
	if p.protocol == 6 {
		for i, present := range [5]bool{
			p.flags&0x12 == 0x02, p.flags&0x12 == 0x12, p.flags&0x01 != 0, p.flags&0x04 != 0, p.data,
		} {
			if present && (direction.marks[i] == 0 || stamp < direction.marks[i]) {
				direction.marks[i] = stamp
			}
		}
	}
}

func (tap *traceTap) read(pkt *stack.PacketBuffer) {
	if t := tap.session.Load(); t != nil {
		now := time.Now()
		if t.active(now) {
			if info, ok := t.classify(pkt, true); ok {
				t.record(info, now)
			}
		}
	}
}

func (tap *traceTap) write(packets stack.PacketBufferList, send func(stack.PacketBufferList) (int, tcpip.Error)) (int, tcpip.Error) {
	t := tap.session.Load()
	if t == nil || !t.active(time.Now()) {
		return send(packets)
	}
	// WritePackets takes ownership of its list. Retain only classifications
	// before delegating and count only the prefix actually accepted afterward.
	var samples [maxTraceBatch]tracePacket
	rows := packets.AsSlice()
	for i, pkt := range rows[:min(len(rows), maxTraceBatch)] {
		if info, ok := t.classify(pkt, false); ok {
			samples[i] = info
		}
	}
	count, err := send(packets)
	now := time.Now()
	for _, sample := range samples[:min(count, len(rows), maxTraceBatch)] {
		if sample.family != 0 {
			t.record(sample, now)
		}
	}
	if count > maxTraceBatch {
		t.mu.Lock()
		if t.active(now) {
			t.limited = true
			t.uninspectedWrites += uint32(count - maxTraceBatch)
		}
		t.mu.Unlock()
	}
	return count, err
}

var carrierCodes = [dialOutcomeCount]string{"connected", "socket_protection", "timeout", "refused", "io"}
var tcpMarkers = [5]string{"syn", "syn_ack", "fin", "rst", "data"}

type traceEvent struct {
	Stage      string `json:"stage"`
	Direction  string `json:"direction"`
	Code       string `json:"code"`
	AtMs       int64  `json:"atMs"`
	DurationMs *int64 `json:"durationMs,omitempty"`
	Family     byte   `json:"family,omitempty"`
	Flow       int    `json:"flow,omitempty"`
	key        [32]byte
}

func keepTraceEvent(rows *[]traceEvent, event traceEvent, dropped *uint32) {
	if len(*rows) == maxTraceErrors {
		copy(*rows, (*rows)[1:])
		(*rows)[maxTraceErrors-1] = event
		(*dropped)++
		return
	}
	*rows = append(*rows, event)
}

func (t *trafficTrace) recordClosure(p tracePacket, flow *traceFlow, now time.Time) {
	code := "fin"
	if p.flags&0x04 != 0 {
		code = "rst"
	}
	for _, e := range t.closures {
		if e.key == p.key && e.Code == code {
			return
		}
	}
	e := traceEvent{Stage: "tun", Direction: "down", Code: code, AtMs: now.Sub(t.start).Milliseconds(),
		Family: p.family, Flow: flow.id, key: p.key}
	keepTraceEvent(&t.closures, e, &t.droppedClosures)
}

func (tap *traceTap) dial(outcome traceDialOutcome, duration time.Duration) {
	if t := tap.session.Load(); t != nil {
		t.mu.Lock()
		defer t.mu.Unlock()
		now := time.Now()
		if !t.active(now) {
			return
		}
		if t.dial[outcome] < 9999 {
			t.dial[outcome]++
		}
		if outcome != traceDialConnected {
			ms := duration.Milliseconds()
			keepTraceEvent(&t.dialErrors, traceEvent{Stage: "carrier_tcp", Direction: "up",
				Code: carrierCodes[outcome], AtMs: now.Sub(t.start).Milliseconds(), DurationMs: &ms}, &t.droppedDialErrors)
		}
	}
}

func (t *trafficTrace) stop() { t.stopped.Store(true) }

type traceDirectionSummary struct {
	Packets uint64           `json:"packets"`
	FirstMs int64            `json:"firstMs"`
	LastMs  int64            `json:"lastMs"`
	Tcp     map[string]int64 `json:"tcp,omitempty"`
}

type traceFlowSummary struct {
	ID       int                    `json:"id"`
	Protocol string                 `json:"protocol"`
	Family   byte                   `json:"family"`
	Up       *traceDirectionSummary `json:"up,omitempty"`
	Down     *traceDirectionSummary `json:"down,omitempty"`
}

func summarizeDirection(d traceDirection) *traceDirectionSummary {
	if d.packets == 0 {
		return nil
	}
	r := &traceDirectionSummary{Packets: d.packets, FirstMs: d.first - 1, LastMs: d.last - 1}
	for i, stamp := range d.marks {
		if stamp != 0 {
			if r.Tcp == nil {
				r.Tcp = make(map[string]int64)
			}
			r.Tcp[tcpMarkers[i]] = stamp - 1
		}
	}
	return r
}

type traceSummary struct {
	StartedAt         time.Time          `json:"startedAtUtc"`
	Observed          uint64             `json:"observedPackets"`
	ObservedIPv4      uint64             `json:"observedIPv4Packets"`
	ObservedIPv6      uint64             `json:"observedIPv6Packets"`
	EvictedFlows      uint32             `json:"evictedFlows"`
	Truncated         bool               `json:"truncated"`
	DroppedPackets    uint32             `json:"droppedPackets"`
	UninspectedWrites uint32             `json:"uninspectedWrites"`
	DroppedClosures   uint32             `json:"droppedClosures"`
	DroppedDialErrors uint32             `json:"droppedDialErrors"`
	Flows             []traceFlowSummary `json:"flows"`
	Closures          []traceEvent       `json:"closuresWithoutObservedDownData"`
	DialErrors        []traceEvent       `json:"carrierErrors"`
	Carrier           map[string]uint16  `json:"carrierCounters"`
}

func (t *trafficTrace) summary() string {
	t.mu.Lock()
	defer t.mu.Unlock()
	r := traceSummary{
		StartedAt: t.start.UTC(), Observed: t.seen, ObservedIPv4: t.seen - t.seenIPv6, ObservedIPv6: t.seenIPv6,
		EvictedFlows: t.evictedFlows, Truncated: t.limited || t.evictedFlows != 0 || t.droppedClosures != 0 || t.droppedDialErrors != 0,
		DroppedPackets: t.droppedPackets, UninspectedWrites: t.uninspectedWrites, DroppedClosures: t.droppedClosures,
		DroppedDialErrors: t.droppedDialErrors, Flows: make([]traceFlowSummary, 0, len(t.order)),
		Closures: append([]traceEvent{}, t.closures...), DialErrors: append([]traceEvent{}, t.dialErrors...),
		Carrier: make(map[string]uint16, len(carrierCodes)),
	}
	for i, code := range carrierCodes {
		r.Carrier[code] = t.dial[i]
	}
	for _, flow := range t.order {
		protocol := "tcp"
		if flow.packet.protocol == 17 {
			protocol = "udp"
		}
		r.Flows = append(r.Flows, traceFlowSummary{ID: flow.id, Protocol: protocol, Family: flow.packet.family,
			Up: summarizeDirection(flow.directions[0]), Down: summarizeDirection(flow.directions[1])})
	}
	data, err := json.Marshal(r)
	if err != nil {
		return ""
	}
	return string(data)
}
