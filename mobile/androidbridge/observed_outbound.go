package androidbridge

import (
	"context"
	"time"

	"github.com/xtls/xray-core/app/proxyman"
	"github.com/xtls/xray-core/common"
	"github.com/xtls/xray-core/common/buf"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/outbound"
	"github.com/xtls/xray-core/transport"
)

const proxyTag = "vpn"

// observedHandler counts the traffic and outcome of each connection the VPN
// outbound carries. It forwards every call to the original handler.
type observedHandler struct {
	outbound.Handler
	diag *diagnostics
}

func (h *observedHandler) Dispatch(ctx context.Context, link *transport.Link) {
	c := h.diag.openConn(ctx)
	defer h.diag.closeConn(c)
	h.Handler.Dispatch(ctx, &transport.Link{
		Reader: &countingReader{inner: link.Reader, conn: c},
		Writer: &countingWriter{inner: link.Writer, conn: c, diag: h.diag},
	})
}

// observeOutbound replaces the VPN outbound of a new, not yet started engine
// with an observed wrapper. It returns false when the engine has no such outbound.
func observeOutbound(instance *core.Instance, diag *diagnostics) bool {
	manager, ok := instance.GetFeature(outbound.ManagerType()).(outbound.Manager)
	if !ok {
		return false
	}
	original := manager.GetHandler(proxyTag)
	if original == nil || manager.GetDefaultHandler() != original || muxEnabled(original) {
		return false
	}
	ctx := context.Background()
	if manager.RemoveHandler(ctx, proxyTag) != nil {
		return false
	}
	if err := manager.AddHandler(ctx, &observedHandler{Handler: original, diag: diag}); err != nil {
		// Restore the original so the engine keeps working without diagnostics.
		_ = manager.AddHandler(ctx, original)
		return false
	}
	return true
}

// muxEnabled reports whether the handler multiplexes connections. Xray's mux
// client expects its own link reader types, so such a handler is not wrapped.
func muxEnabled(h outbound.Handler) bool {
	settings := h.SenderSettings()
	if settings == nil {
		return false
	}
	instance, err := settings.GetInstance()
	if err != nil {
		return true
	}
	config, ok := instance.(*proxyman.SenderConfig)
	return !ok || config.GetMultiplexSettings().GetEnabled()
}

// countingReader carries data from apps to the server.
type countingReader struct {
	inner buf.Reader
	conn  *diagConn
}

func (r *countingReader) ReadMultiBuffer() (buf.MultiBuffer, error) {
	mb, err := r.inner.ReadMultiBuffer()
	r.conn.up.Add(int64(mb.Len()))
	return mb, err
}

// ReadMultiBufferTimeout keeps the early-data path of outbounds that probe for it.
func (r *countingReader) ReadMultiBufferTimeout(d time.Duration) (buf.MultiBuffer, error) {
	if timed, ok := r.inner.(buf.TimeoutReader); ok {
		mb, err := timed.ReadMultiBufferTimeout(d)
		r.conn.up.Add(int64(mb.Len()))
		return mb, err
	}
	return r.ReadMultiBuffer()
}

func (r *countingReader) Interrupt() { _ = common.Interrupt(r.inner) }

func (r *countingReader) Close() error { return common.Close(r.inner) }

// countingWriter carries data from the server back to apps.
type countingWriter struct {
	inner buf.Writer
	conn  *diagConn
	diag  *diagnostics
}

func (w *countingWriter) WriteMultiBuffer(mb buf.MultiBuffer) error {
	if n := int64(mb.Len()); n > 0 {
		if w.conn.down.Add(n) == n {
			w.diag.firstResponse(w.conn)
		}
	}
	return w.inner.WriteMultiBuffer(mb)
}

func (w *countingWriter) Interrupt() { _ = common.Interrupt(w.inner) }

func (w *countingWriter) Close() error { return common.Close(w.inner) }
