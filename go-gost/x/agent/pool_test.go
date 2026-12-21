package agent

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"io"
	"net"
	"sync/atomic"
	"testing"
	"time"

	"github.com/go-gost/core/dialer"
	"github.com/go-gost/core/listener"
	_ "github.com/go-gost/x/dialer/tls"
	"github.com/go-gost/x/internal/ptls"
	_ "github.com/go-gost/x/listener/tls"
	"github.com/go-gost/x/metadata"
	"github.com/go-gost/x/registry"
)

type countingDialer struct {
	net.Dialer
	calls atomic.Int32
}

func (d *countingDialer) Dial(ctx context.Context, network, addr string) (net.Conn, error) {
	d.calls.Add(1)
	return d.DialContext(ctx, network, addr)
}

func TestPoolTransfers(t *testing.T) {
	const service = "1_2_0_tls"
	cert := relayCertificate(t, 8)
	roots := x509.NewCertPool()
	roots.AddCert(cert.Leaf)
	var denied atomic.Bool
	server := &tls.Config{MinVersion: tls.VersionTLS13, Certificates: []tls.Certificate{*cert}, ClientAuth: tls.RequireAndVerifyClientCert, ClientCAs: roots, VerifyConnection: func(tls.ConnectionState) error {
		if denied.Load() {
			return errors.New("revoked")
		}
		return nil
	}}
	client := &tls.Config{MinVersion: tls.VersionTLS13, Certificates: []tls.Certificate{*cert}, RootCAs: roots, ServerName: relayName, VerifyConnection: func(tls.ConnectionState) error { return nil }}
	md := metadata.NewMetadata(map[string]any{"scheme": "stop=3\n0=110-150\n1=200-250\n2=90-120"})
	ln := registry.ListenerRegistry().Get(ptls.PoolProtocol)(listener.AddrOption("127.0.0.1:0"), listener.ServiceOption(service), listener.TLSConfigOption(server))
	if err := ln.Init(md); err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				c.SetDeadline(time.Now().Add(10 * time.Second))
				io.Copy(c, c)
			}()
		}
	}()
	d := registry.DialerRegistry().Get(ptls.PoolProtocol)(dialer.TLSConfigOption(client))
	if err := d.Init(md); err != nil {
		t.Fatal(err)
	}
	counter := &countingDialer{}
	open := func() (net.Conn, error) {
		ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
		defer cancel()
		c, err := d.Dial(ctx, ln.Addr().String(), dialer.NetDialerDialOption(counter))
		if err != nil {
			return nil, err
		}
		return d.(dialer.Handshaker).Handshake(ctx, c)
	}
	connect := func() net.Conn {
		t.Helper()
		c, err := open()
		if err != nil {
			t.Fatal(err)
		}
		c.SetDeadline(time.Now().Add(4 * time.Second))
		return c
	}
	transfer := func(c net.Conn, i byte) {
		t.Helper()
		data := make([]byte, 32769)
		for j := range data {
			data[j] = byte(j) + i
		}
		if _, err := c.Write(data); err != nil {
			t.Fatal(err)
		}
		got := make([]byte, len(data))
		if _, err := io.ReadFull(c, got); err != nil || string(data) != string(got) {
			t.Fatalf("flow %d: %v, payload equal: %t", i, err, string(data) == string(got))
		}
	}
	for i := range 100 {
		c := connect()
		transfer(c, byte(i))
		if err := c.Close(); err != nil {
			t.Fatal(err)
		}
	}
	if counter.calls.Load() != 1 {
		t.Fatalf("100 sequential flows used %d TCP connections", counter.calls.Load())
	}
	first := connect()
	defer first.Close()
	second := connect()
	transfer(first, 101)
	transfer(second, 102)
	if counter.calls.Load() != 2 {
		t.Fatalf("concurrent flows used %d connections", counter.calls.Load())
	}
	second.Close()
	next, err := ptls.Parse("stop=1\n0=90-150")
	if err != nil {
		t.Fatal(err)
	}
	ptls.Update(service, next)
	third := connect()
	transfer(third, 103)
	transfer(first, 104)
	third.Close()
	if counter.calls.Load() != 3 {
		t.Fatalf("rotation used %d connections", counter.calls.Load())
	}
	type result struct {
		c   net.Conn
		err error
	}
	opened := make(chan result, 8)
	for range cap(opened) {
		go func() {
			c, err := open()
			opened <- result{c, err}
		}()
	}
	var streams []net.Conn
	for range cap(opened) {
		r := <-opened
		if r.err != nil {
			t.Fatal(r.err)
		}
		r.c.SetDeadline(time.Now().Add(4 * time.Second))
		streams = append(streams, r.c)
	}
	if counter.calls.Load() != 10 {
		t.Fatalf("unexpected sharing across parallel flows: %d", counter.calls.Load())
	}
	for i, c := range streams {
		transfer(c, byte(i+120))
		c.Close()
	}
	denied.Store(true)
	if c, err := open(); err == nil {
		c.Close()
		t.Fatal("revoked peer accepted")
	}
}
