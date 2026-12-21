package agent

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func relayCertificate(t *testing.T, n int64) *tls.Certificate {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{SerialNumber: big.NewInt(n), DNSNames: []string{relayName}, NotBefore: time.Now().Add(-time.Minute), NotAfter: time.Now().Add(time.Hour)}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	leaf, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatal(err)
	}
	return &tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key, Leaf: leaf}
}

func relayPeers(t *testing.T, denied *atomic.Bool) (*Client, *Client, []*tls.Certificate) {
	t.Helper()
	panel := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if denied.Load() || r.URL.Path != "/agent/peer" {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		w.Write([]byte("ok"))
	}))
	t.Cleanup(panel.Close)
	roots := x509.NewCertPool()
	certs := []*tls.Certificate{relayCertificate(t, 1), relayCertificate(t, 2), relayCertificate(t, 3)}
	for _, cert := range certs {
		roots.AddCert(cert.Leaf)
	}
	endpoint := func(cert *tls.Certificate) *Client {
		c := &Client{roots: roots, http: panel.Client()}
		c.current.Store(cert)
		c.config.Address = strings.TrimPrefix(panel.URL, "https://")
		return c
	}
	return endpoint(certs[0]), endpoint(certs[1]), certs
}

func relayConfig(t *testing.T, c *Client, name string, exit bool, transport string) *tls.Config {
	t.Helper()
	previous := Management()
	defer SetManagement(previous)
	SetManagement(c)
	cfg, err := RelayTLS(name, exit, transport)
	if err != nil {
		t.Fatal(err)
	}
	return cfg
}

func TestRelayResumption(t *testing.T) {
	var denied atomic.Bool
	client, server, certs := relayPeers(t, &denied)
	cc := relayConfig(t, client, "node-1_2_0", false, "ptls")
	sc := relayConfig(t, server, "1_2_0_tls", true, "ptls")
	connect := func(cfg *tls.Config, wantResume, wantSuccess bool) {
		t.Helper()
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer ln.Close()
		done := make(chan error, 1)
		go func() {
			raw, e := ln.Accept()
			if e != nil {
				done <- e
				return
			}
			defer raw.Close()
			raw.SetDeadline(time.Now().Add(3 * time.Second))
			_, e = tls.Server(raw, cfg).Write([]byte{1})
			done <- e
		}()
		raw, err := net.DialTimeout("tcp", ln.Addr().String(), time.Second)
		if err != nil {
			t.Fatal(err)
		}
		defer raw.Close()
		raw.SetDeadline(time.Now().Add(3 * time.Second))
		conn := tls.Client(raw, cc)
		_, err = conn.Read(make([]byte, 1))
		other := <-done
		if (err == nil) != wantSuccess || (wantSuccess && (other != nil || conn.ConnectionState().DidResume != wantResume)) {
			t.Fatalf("resumed=%v want=%v client=%v server=%v", conn.ConnectionState().DidResume, wantResume, err, other)
		}
	}
	connect(sc, false, true)
	connect(sc, true, true)
	server.current.Store(certs[2])
	connect(sc, false, true)
	connect(sc, true, true)
	client.current.Store(certs[1])
	connect(sc, false, true)
	denied.Store(true)
	connect(sc, false, false)
	denied.Store(false)
	connect(relayConfig(t, server, "2_2_0_tls", true, "ptls"), false, false)
}
