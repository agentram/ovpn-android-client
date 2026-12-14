//go:build android

package androidbridge

import (
	"os"
	"runtime"
	"strings"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

type allowAllSockets struct{}

func (allowAllSockets) Protect(int32) bool { return true }

const (
	restartLink = "vless://389fa2c5-8d43-47fc-a223-1bd35ed2f02b@restart.example.test:443?security=tls&type=tcp" +
		"&sni=restart.example.test&encryption=none&flow=xtls-rprx-vision&fp=chrome#Restart"
	switchLink = "vless://5f0c1a43-7f0e-4d7b-9a55-0f7e6a3c2b18@switch.example.test:8443?security=tls&type=tcp" +
		"&sni=switch.example.test&encryption=none&flow=xtls-rprx-vision&fp=firefox#Switch"
)

// openDescriptors lists this process's descriptors with what they point to.
func openDescriptors(t *testing.T) map[string]string {
	t.Helper()
	entries, err := os.ReadDir("/proc/self/fd")
	if err != nil {
		t.Fatal(err)
	}
	open := make(map[string]string, len(entries))
	for _, entry := range entries {
		target, err := os.Readlink("/proc/self/fd/" + entry.Name())
		if err == nil {
			open[entry.Name()] = target
		}
	}
	return open
}

// settledGoroutines runs GC and waits up to 3 s until the goroutine count is at
// most limit, or, with a negative limit, unchanged for half a second.
func settledGoroutines(limit int) int {
	deadline := time.Now().Add(3 * time.Second)
	previous, stable := -1, 0
	for {
		runtime.GC()
		n := runtime.NumGoroutine()
		if n == previous {
			stable++
		} else {
			previous, stable = n, 0
		}
		if (limit >= 0 && n <= limit) || (limit < 0 && stable >= 10) || time.Now().After(deadline) {
			return n
		}
		time.Sleep(50 * time.Millisecond)
	}
}

// The service keeps one TUN across engine restarts: every failed attempt, every
// network change and every profile switch stops the engine and starts a new
// one on the same descriptor. Each stop must end that run's packet reader and
// release every descriptor the run opened, while the service's TUN stays open.
//
// The test needs Linux descriptors and the patched Android TUN, so it runs on
// an Android emulator: see scripts/bridge_device_test.sh.
func TestEngineRestartsReleaseReadersAndDescriptors(t *testing.T) {
	pair, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer unix.Close(pair[0])
	defer unix.Close(pair[1])
	packet := make([]byte, 20)
	packet[0] = 0x45 // An IPv4 header, so the reader has something to dispatch.
	run := func(link string) {
		if code := Start(link, "127.0.0.1", int32(pair[1]), allowAllSockets{}); code != "" {
			t.Fatalf("start: %s", code)
		}
		if _, err := unix.Write(pair[0], packet); err != nil {
			t.Fatalf("write a packet to the engine: %v", err)
		}
		time.Sleep(100 * time.Millisecond)
		Stop()
	}
	run(restartLink)
	// Take the baseline the way the end state is taken: after GC, once the
	// goroutines of the first run have ended.
	baseGoroutines := settledGoroutines(-1)
	baseDescriptors := openDescriptors(t)

	const runs = 12
	for i := 0; i < runs; i++ {
		if i%3 == 2 {
			run(switchLink)
		} else {
			run(restartLink)
		}
	}
	if n := settledGoroutines(baseGoroutines + 2); n > baseGoroutines+2 {
		buf := make([]byte, 1<<20)
		t.Fatalf("goroutines grew from %d to %d after %d engine restarts\n%s",
			baseGoroutines, n, runs, buf[:runtime.Stack(buf, true)])
	}
	var leaked []string
	for fd, target := range openDescriptors(t) {
		if before, ok := baseDescriptors[fd]; !ok || before != target {
			leaked = append(leaked, fd+" -> "+target)
		}
	}
	if len(leaked) > 0 {
		t.Fatalf("%d descriptors left open after %d engine restarts: %s",
			len(leaked), runs, strings.Join(leaked, ", "))
	}
	if _, err := unix.FcntlInt(uintptr(pair[1]), unix.F_GETFD, 0); err != nil {
		t.Fatalf("the service TUN was closed: %v", err)
	}
	if Status() != "stopped" {
		t.Fatalf("status after stop: %s", Status())
	}
}
