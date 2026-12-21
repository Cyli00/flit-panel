package agent

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"strings"
	"sync/atomic"
	"time"

	"github.com/go-gost/x/internal/ptls"
)

const RelayProtocol = "flit-tls"
const relayName = "relay.flit.internal"

var management atomic.Pointer[Client]
var relayService = regexp.MustCompile(`^[1-9][0-9]{0,9}_[1-9][0-9]{0,9}_(0|[1-9][0-9]{0,9})$`)

func SetManagement(client *Client) { management.Store(client) }
func Management() *Client          { return management.Load() }

type relayPermit struct {
	client    *Client
	name      string
	exit      bool
	protocol  string
	transport string
	pending   chan struct{}
	approved  string
	expires   time.Time
}

func ValidRelayService(name string) bool { return relayService.MatchString(name) }

func RelayTLS(name string, exit bool, transport string) (*tls.Config, error) {
	padded := ptls.IsProtocol(transport)
	c := Management()
	if c == nil || c.current.Load() == nil {
		return nil, errors.New("节点尚未接入")
	}
	var found bool
	if exit {
		name, found = strings.CutSuffix(name, "_tls")
	} else {
		name, found = strings.CutPrefix(name, "node-")
	}
	if !found || !ValidRelayService(name) {
		return nil, errors.New("无效的双向验证隧道名称")
	}
	var prefix string
	switch transport {
	case RelayProtocol:
		prefix = "flit-relay/1/"
	case ptls.Protocol:
		prefix = "flit-ptls/1/"
	case ptls.PoolProtocol:
		prefix = "flit-ptls/2/"
	default:
		return nil, errors.New("无效的隧道传输协议")
	}
	limit := 1
	if padded {
		limit = 16
	}
	grant := &relayPermit{client: c, name: name, exit: exit, transport: transport, pending: make(chan struct{}, limit), protocol: prefix + digest([]byte(name))}
	cfg := &tls.Config{MinVersion: tls.VersionTLS13, NextProtos: []string{grant.protocol},
		VerifyConnection: grant.verify, SessionTicketsDisabled: !padded}
	if exit {
		cfg.ClientCAs = c.roots
		cfg.ClientAuth = tls.RequireAndVerifyClientCert
		cfg.GetCertificate = func(*tls.ClientHelloInfo) (*tls.Certificate, error) {
			cert := c.current.Load()
			if cert == nil || cert.Leaf == nil {
				return nil, errors.New("节点尚未接入")
			}
			if err := cert.Leaf.VerifyHostname(relayName); err != nil {
				return nil, fmt.Errorf("需续期节点证书: %w", err)
			}
			return cert, nil
		}
	} else {
		cfg.ServerName = relayName
		cfg.RootCAs = c.roots
		cfg.GetClientCertificate = c.TLSConfig().GetClientCertificate
	}
	if padded {
		enableRelayTickets(cfg, c, exit)
	}
	return cfg, nil
}

func (p *relayPermit) verify(state tls.ConnectionState) error {
	if state.NegotiatedProtocol != p.protocol || len(state.VerifiedChains) == 0 || len(state.PeerCertificates) == 0 {
		return errors.New("拒绝未认证或跨转发的隧道")
	}
	now := time.Now()
	local := p.client.current.Load()
	if local == nil || local.Leaf == nil || now.Before(local.Leaf.NotBefore) || !now.Before(local.Leaf.NotAfter) ||
		now.Before(state.PeerCertificates[0].NotBefore) || !now.Before(state.PeerCertificates[0].NotAfter) {
		return errors.New("隧道证书已失效")
	}
	fingerprint := digest(state.PeerCertificates[0].RawSubjectPublicKeyInfo)
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	padded := ptls.IsProtocol(p.transport)
	select {
	case p.pending <- struct{}{}:
		defer func() { <-p.pending }()
	case <-ctx.Done():
		return ctx.Err()
	}
	if !padded && fingerprint == p.approved && time.Now().Before(p.expires) {
		return nil
	}
	payload, err := json.Marshal(struct {
		Service string `json:"service"`
		Peer    string `json:"peer"`
		Exit    bool   `json:"exit"`
		Padded  bool   `json:"padded"`
		Reuse   bool   `json:"reuse,omitempty"`
	}{p.name, fingerprint, p.exit, padded, p.transport == ptls.PoolProtocol})
	if err != nil {
		return err
	}
	reply, err := p.client.post(ctx, "/agent/peer", "application/json", payload, "")
	if err != nil {
		return fmt.Errorf("面板未确认隧道对端: %w", err)
	}
	if string(reply) != "ok" {
		return errors.New("隧道对端未授权")
	}
	if !padded {
		p.approved = fingerprint
		p.expires = now.Add(30 * time.Second)
	}
	return nil
}
