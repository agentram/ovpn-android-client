package androidbridge

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"strings"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

func traceTestPacket(up bool, clientPort uint16, protocol, flags byte, payload string) []byte {
	header := 20
	if protocol == 17 {
		header = 8
	}
	p := make([]byte, 20+header+len(payload))
	p[0], p[9] = 0x45, protocol
	binary.BigEndian.PutUint16(p[2:4], uint16(len(p)))
	from, to := []byte{192, 0, 2, 13}, []byte{198, 51, 100, 21}
	servicePort := uint16(443)
	if protocol == 6 {
		servicePort = 80
	}
	if !up {
		from, to = to, from
		clientPort, servicePort = servicePort, clientPort
	}
	copy(p[12:16], from)
	copy(p[16:20], to)
	binary.BigEndian.PutUint16(p[20:22], clientPort)
	binary.BigEndian.PutUint16(p[22:24], servicePort)
	if protocol == 6 {
		p[32], p[33] = 0x50, flags
	} else {
		binary.BigEndian.PutUint16(p[24:26], uint16(header+len(payload)))
	}
	copy(p[20+header:], payload)
	return p
}

func TestTrafficTraceDistinguishesResponseAndEarlyClosure(t *testing.T) {
	trace := newTrafficTrace(time.Now())
	tap := new(traceTap)
	tap.session.Store(trace)
	const body = "HTTP/1.1 200 OK\r\n\r\nprivate fixture payload"
	deliver := func(up bool, port uint16, protocol, flags byte, payload string, accepted bool) {
		t.Helper()
		want := traceTestPacket(up, port, protocol, flags, payload)
		packet := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(bytes.Clone(want))})
		if up {
			tap.read(packet)
			got := bytes.Join(packet.AsSlices(), nil)
			packet.DecRef()
			if !bytes.Equal(got, want) {
				t.Fatal("incoming packet was changed")
			}
			return
		}
		var batch stack.PacketBufferList
		batch.PushBack(packet)
		count, err := tap.write(batch, func(received stack.PacketBufferList) (int, tcpip.Error) {
			defer received.DecRef()
			if len(received.AsSlice()) != 1 || !bytes.Equal(bytes.Join(received.AsSlice()[0].AsSlices(), nil), want) {
				t.Fatal("outgoing packet was changed")
			}
			if !accepted {
				return 0, &tcpip.ErrAborted{}
			}
			return 1, nil
		})
		if accepted != (count == 1 && err == nil) {
			t.Fatal("writer result was changed")
		}
	}
	for _, port := range []uint16{50001, 50002, 50003} {
		deliver(true, port, 6, 0x02, "", true)
		deliver(false, port, 6, 0x12, "", port != 50003)
	}
	deliver(false, 50001, 6, 0x18, body, true)
	deliver(false, 50002, 6, 0x14, "", true)
	deliver(true, 50004, 17, 0, "private datagram", true)
	deliver(false, 50004, 17, 0, "must not be counted", false)
	deliver(true, 50005, 17, 0, "private datagram", true)
	deliver(false, 50005, 17, 0, "reply payload", true)
	r := decodeTrace(t, trace)
	if len(r.Flows) != 5 || len(r.Closures) != 1 {
		t.Fatal("trace lost a flow or its early closure")
	}
	good, early, failed := r.Flows[0].Down, r.Flows[1].Down, r.Flows[2].Down
	if _, data := good.Tcp["data"]; !data ||
		early.Packets != 2 || failed != nil || r.Closures[0].Code != "rst" || r.Closures[0].Flow != 2 ||
		r.Flows[3].Down != nil || r.Flows[4].Down.Packets != 1 {
		t.Fatal("trace did not distinguish the data paths")
	}
	for _, secret := range []string{"private", "reply payload", "192.0.2", "198.51.100", "50001", "port 80", "port 443"} {
		if strings.Contains(trace.summary(), secret) {
			t.Fatal("trace leaked a packet or connection field")
		}
	}
}

func TestTrafficTraceStopsAndBoundsFlowDetailsWhileCountingPackets(t *testing.T) {
	now := time.Now()
	trace := newTrafficTrace(now)
	const packets = 70_000
	for i := 0; i < packets; i++ {
		p := tracePacket{protocol: 6, family: 4, up: true, flags: 0x02}
		binary.BigEndian.PutUint32(p.key[:4], uint32(i))
		trace.record(p, now)
	}
	summary := decodeTrace(t, trace)
	if summary.Observed != packets || summary.ObservedIPv4 != packets || len(summary.Flows) != maxTraceFlows ||
		!summary.Truncated || summary.EvictedFlows != packets-maxTraceFlows {
		t.Fatal("flow details did not rotate while retaining counters")
	}
	if len(trace.summary()) > 6144 {
		t.Fatal("capture exceeded its report budget")
	}
	for _, stop := range []bool{true, false} {
		trace = newTrafficTrace(now)
		end := now.Add(traceDuration)
		if stop {
			trace.stop()
			end = now
		}
		trace.record(tracePacket{family: 4}, end)
		if trace.seen != 0 || len(trace.order) != 0 {
			t.Fatal("stopped or expired trace accepted a packet")
		}
	}
}

func TestTrafficTraceReportsFirstAndLastPacketOnNativeClock(t *testing.T) {
	start := time.Date(2026, 1, 1, 0, 0, 0, 123_000_000, time.UTC)
	trace := newTrafficTrace(start)
	packet := tracePacket{family: 4, protocol: 17, up: true}
	record := func(ms int) {
		trace.record(packet, start.Add(time.Duration(ms)*time.Millisecond))
	}
	record(99)
	record(0) // An older callback can take the capture lock later.
	record(120)
	packet.up = false
	record(110)
	record(100)

	packet = tracePacket{family: 6, protocol: 6, up: true, flags: 0x02}
	packet.key[0] = 1
	record(200)
	record(190)
	r := decodeTrace(t, trace)
	if !r.StartedAt.Equal(start) || len(r.Flows) != 2 {
		t.Fatal("native start or captured flows were lost")
	}
	up, down, tcp := r.Flows[0].Up, r.Flows[0].Down, r.Flows[1].Up
	if up.FirstMs != 0 || up.LastMs != 120 || down.FirstMs != 100 || down.LastMs != 110 ||
		tcp.FirstMs != 190 || tcp.LastMs != 200 || tcp.Tcp["syn"] != 190 || r.Flows[1].Down != nil {
		t.Fatal("incorrect directional packet times")
	}
}

func TestTrafficTraceRetainsFailuresAfterOrdinaryCapacity(t *testing.T) {
	now := time.Now()
	trace := newTrafficTrace(now)
	tap := new(traceTap)
	tap.session.Store(trace)
	for i := 0; i < maxTraceFlows+1; i++ {
		p := tracePacket{protocol: 6, family: 4, up: true, flags: 0x02}
		binary.BigEndian.PutUint16(p.key[:2], uint16(i))
		trace.record(p, now)
	}
	// An existing connection with no observed SYN is not proof of early closure.
	trace.record(tracePacket{protocol: 6, family: 6, flags: 0x04}, now)
	for i := 0; i < maxTraceErrors+2; i++ {
		stamp := now.Add(time.Duration(i+1) * time.Millisecond)
		p := tracePacket{protocol: 6, family: 6, up: true, flags: 0x02}
		binary.BigEndian.PutUint16(p.key[:2], uint16(100+i))
		trace.record(p, stamp)
		p.up, p.flags = false, 0x04
		trace.record(p, stamp)
		tap.dial(traceDialProtect, 7*time.Millisecond)
	}
	r := decodeTrace(t, trace)
	if !r.Truncated || r.DroppedPackets != 1 || r.DroppedClosures != 2 || r.DroppedDialErrors != 2 ||
		len(r.Closures) != maxTraceErrors || len(r.DialErrors) != maxTraceErrors {
		t.Fatal("ordinary packets displaced reserved diagnostic events")
	}
	e := r.Closures[len(r.Closures)-1]
	carrier := r.DialErrors[len(r.DialErrors)-1]
	if e.Code != "rst" || e.Family != 6 || e.Flow != r.Flows[len(r.Flows)-1].ID || e.Direction != "down" ||
		e.AtMs != maxTraceErrors+2 || carrier.Code != "socket_protection" ||
		carrier.DurationMs == nil || *carrier.DurationMs != 7 {
		t.Fatal("unexpected normalized failure evidence")
	}
}

func decodeTrace(t *testing.T, trace *trafficTrace) traceSummary {
	t.Helper()
	var summary traceSummary
	if err := json.Unmarshal([]byte(trace.summary()), &summary); err != nil {
		t.Fatal("trace export is not JSON")
	}
	return summary
}
