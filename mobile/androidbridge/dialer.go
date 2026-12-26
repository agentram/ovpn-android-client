package androidbridge

import (
	"context"
	"errors"
	"net"
	"sync"
	"syscall"
	"time"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/transport/internet"
)

// SocketProtector protects and binds a socket to the chosen physical network.
type SocketProtector interface {
	Protect(fd int32) bool
}

// dialTarget is the only server that an engine may reach.
type dialTarget struct {
	address   xnet.Destination
	protector SocketProtector
	ctx       context.Context
	diag      *diagnostics
	trace     func(traceDialOutcome, time.Duration)
}

// protectedDialer keeps one target for each engine: the VPN and a check of another
// profile never use the sockets of each other.
type protectedDialer struct {
	mu      sync.RWMutex
	targets map[*core.Instance]*dialTarget
}

// dialer serves every engine of the app. The mobile build installs it as Xray's only dialer.
var dialer protectedDialer

func (d *protectedDialer) allow(engine *core.Instance, target *dialTarget) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.targets == nil {
		d.targets = make(map[*core.Instance]*dialTarget)
	}
	d.targets[engine] = target
}

func (d *protectedDialer) forget(engine *core.Instance) {
	d.mu.Lock()
	defer d.mu.Unlock()
	delete(d.targets, engine)
}

func (d *protectedDialer) target(engine *core.Instance) *dialTarget {
	d.mu.RLock()
	defer d.mu.RUnlock()
	return d.targets[engine]
}

var errBlockedSocket = errors.New("outbound socket blocked")

func (d *protectedDialer) Dial(ctx context.Context, _ xnet.Address, dest xnet.Destination, _ *internet.SocketConfig) (net.Conn, error) {
	target := d.target(core.FromContext(ctx))
	if target == nil || dest != target.address || target.ctx.Err() != nil {
		return nil, errBlockedSocket
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	stop := context.AfterFunc(target.ctx, cancel)
	defer stop()
	if dest.Network == xnet.Network_UDP {
		return dialUDP(ctx, dest, target)
	}
	dialer := net.Dialer{
		Timeout: 8 * time.Second,
		ControlContext: func(_ context.Context, _, _ string, c syscall.RawConn) error {
			return protectSocket(c, target)
		},
	}
	started := time.Now()
	conn, err := dialer.DialContext(ctx, "tcp", dest.NetAddr())
	target.diag.carrierDial(carrierCode(err), time.Since(started), dest.Address.IP())
	if target.trace != nil {
		target.trace(classifyCarrierDial(err), time.Since(started))
	}
	if err != nil {
		return nil, err
	}
	// Shut down in-flight traffic as soon as the owning engine is retired.
	return &ownedConn{Conn: conn, stop: context.AfterFunc(target.ctx, func() { _ = conn.Close() })}, nil
}

// dialUDP opens the socket of a QUIC profile. An open socket says nothing about the server yet.
func dialUDP(ctx context.Context, dest xnet.Destination, target *dialTarget) (net.Conn, error) {
	started := time.Now()
	config := net.ListenConfig{Control: func(_, _ string, c syscall.RawConn) error { return protectSocket(c, target) }}
	network := "udp6"
	if dest.Address.Family().IsIPv4() {
		network = "udp4"
	}
	packets, err := config.ListenPacket(ctx, network, ":0")
	code := "opened"
	if err != nil {
		code = carrierCode(err)
	}
	target.diag.carrierDial(code, time.Since(started), dest.Address.IP())
	if target.trace != nil {
		target.trace(classifyCarrierDial(err), time.Since(started))
	}
	if err != nil {
		return nil, err
	}
	socket := packets.(*net.UDPConn)
	owned := &ownedUDPConn{UDPConn: socket, stop: context.AfterFunc(target.ctx, func() { _ = socket.Close() })}
	return &xnet.PacketConnWrapper{PacketConn: owned, Dest: &net.UDPAddr{IP: dest.Address.IP(), Port: int(dest.Port)}}, nil
}

func classifyCarrierDial(err error) traceDialOutcome {
	var netErr net.Error
	switch {
	case err == nil:
		return traceDialConnected
	case errors.Is(err, errBlockedSocket):
		return traceDialProtect
	case errors.Is(err, syscall.ECONNREFUSED):
		return traceDialRefused
	case errors.As(err, &netErr) && netErr.Timeout():
		return traceDialTimeout
	default:
		return traceDialError
	}
}

func (*protectedDialer) DestIpAddress() xnet.IP { return nil }

func protectSocket(raw syscall.RawConn, target *dialTarget) error {
	var allowed bool
	if err := raw.Control(func(fd uintptr) { allowed = target.protector.Protect(int32(fd)) }); err != nil {
		return err
	}
	target.diag.protect(allowed)
	if !allowed {
		return errBlockedSocket
	}
	return nil
}

type ownedConn struct {
	net.Conn
	stop func() bool
}

func (c *ownedConn) Close() error {
	c.stop()
	return c.Conn.Close()
}

// ownedUDPConn keeps the methods of the socket that QUIC needs for its speed.
type ownedUDPConn struct {
	*net.UDPConn
	stop func() bool
}

func (c *ownedUDPConn) Close() error {
	c.stop()
	return c.UDPConn.Close()
}
