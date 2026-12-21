package service

import (
	"bytes"
	"io"
	"net"
	"testing"
	"testing/iotest"

	"github.com/go-gost/x/agent"
)

type streamInput struct {
	net.Conn
	src io.Reader
}

func (s streamInput) Read(p []byte) (int, error) { return s.src.Read(p) }

func TestInboundStream(t *testing.T) {
	for _, tc := range []struct {
		name    string
		input   []byte
		blocked bool
	}{
		{"http", []byte("GET / HTTP/1.1\r\n\r\n"), true},
		{"https-proxy", []byte("CONNECT localhost:443 HTTP/1.1\r\n\r\n"), true},
		{"http2", []byte("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"), true},
		{"tls", []byte{22, 3, 1, 1, 0, 1}, true},
		{"socks4", []byte{4, 1, 0, 80, 127, 0, 0, 1, 0}, true},
		{"socks5", []byte{5, 1, 0}, true},
		{"max-greeting", append([]byte{5, 255}, bytes.Repeat([]byte{2}, 255)...), true},
		{"plain", []byte("GETTING started"), false},
		{"binary", []byte{22, 0, 2}, false},
		{"short", []byte("X"), false},
		{"large", bytes.Repeat([]byte("plain"), 2048), false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			for _, fragmented := range []bool{true, false} {
				var reader io.Reader = bytes.NewReader(tc.input)
				if fragmented {
					reader = iotest.OneByteReader(reader)
				}
				a, b := net.Pipe()
				defer a.Close()
				defer b.Close()
				conn := filterInbound(streamInput{a, reader}, agent.Protocols{HTTP: 1, TLS: 1, Socks: 1})
				got, err := io.ReadAll(conn)
				if tc.blocked {
					if len(got) != 0 || err == nil {
						t.Fatalf("expected block, delivered %d bytes", len(got))
					}
				} else if err != nil || !bytes.Equal(got, tc.input) {
					t.Fatalf("unexpected output: %d bytes, %v", len(got), err)
				}
			}
		})
	}
}
