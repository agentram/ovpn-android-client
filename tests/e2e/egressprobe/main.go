// The emulator runs this HTTPS client as the shell user or as another app, outside XrayKeeper Tunnel.
// Exit code 2 means a problem of the test itself, 1 that the website was not reached.
package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"syscall"
	"time"
)

func main() {
	if len(os.Args) != 2 {
		os.Exit(2)
	}
	pem, err := os.ReadFile("/data/local/tmp/xraykeeper-egress-ca.pem")
	roots := x509.NewCertPool()
	if err != nil || !roots.AppendCertsFromPEM(pem) {
		os.Exit(2)
	}
	dialer := &net.Dialer{}
	client := &http.Client{Timeout: 6 * time.Second, Transport: &http.Transport{
		TLSClientConfig: &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12},
		DialContext: func(ctx context.Context, network, _ string) (net.Conn, error) {
			return dialer.DialContext(ctx, network, os.Args[1])
		},
	}, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	response, err := client.Get("https://www.gstatic.com/xraykeeper-egress-test")
	if err != nil {
		// The system code tells a refused permission from a route that leads nowhere. It holds no address.
		var code syscall.Errno
		var slow net.Error
		if errors.As(err, &code) {
			fmt.Print("failed: ", code.Error())
		} else if errors.As(err, &slow) && slow.Timeout() {
			fmt.Print("failed: timeout")
		}
		os.Exit(1)
	}
	defer response.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(response.Body, 64))
	if err != nil || response.StatusCode != http.StatusOK {
		os.Exit(1)
	}
	fmt.Print(string(raw))
}
