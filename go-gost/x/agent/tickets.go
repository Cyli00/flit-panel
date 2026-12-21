package agent

import (
	"crypto/tls"
	"encoding/binary"
	"errors"
	"time"
)

const relayTicketLifetime = 5 * time.Minute

type relayCache struct {
	tls.ClientSessionCache
	client *Client
}

func (c relayCache) key(key string) string {
	cert := c.client.current.Load()
	if cert == nil || cert.Leaf == nil {
		return ""
	}
	return key + "/" + digest(cert.Leaf.Raw)
}

func (c relayCache) Get(key string) (*tls.ClientSessionState, bool) {
	return c.ClientSessionCache.Get(c.key(key))
}

func (c relayCache) Put(key string, state *tls.ClientSessionState) {
	c.ClientSessionCache.Put(c.key(key), state)
}

func enableRelayTickets(cfg *tls.Config, client *Client, server bool) {
	if !server {
		cfg.ClientSessionCache = relayCache{tls.NewLRUClientSessionCache(1), client}
		return
	}
	cfg.WrapSession = func(cs tls.ConnectionState, state *tls.SessionState) ([]byte, error) {
		cert := client.current.Load()
		if cert == nil || cert.Leaf == nil {
			return nil, errors.New("节点尚未接入")
		}
		stamp := binary.BigEndian.AppendUint64(nil, uint64(time.Now().Add(relayTicketLifetime).Unix()))
		state.Extra = append(state.Extra, append(stamp, digest(cert.Leaf.Raw)...))
		return cfg.EncryptTicket(cs, state)
	}
	cfg.UnwrapSession = func(ticket []byte, cs tls.ConnectionState) (*tls.SessionState, error) {
		state, err := cfg.DecryptTicket(ticket, cs)
		if err != nil || state == nil {
			return nil, err
		}
		cert := client.current.Load()
		if cert == nil || cert.Leaf == nil || len(state.Extra) != 1 {
			return nil, nil
		}
		stamp := state.Extra[0]
		if len(stamp) != 72 || int64(binary.BigEndian.Uint64(stamp)) <= time.Now().Unix() || string(stamp[8:]) != digest(cert.Leaf.Raw) {
			return nil, nil
		}
		return state, nil
	}
}
