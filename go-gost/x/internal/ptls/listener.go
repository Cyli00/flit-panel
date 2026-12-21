package ptls

import (
	"crypto/tls"
	"net"
	"sync"
	"time"
)

var listeners sync.Map

func Register(service string, s *Store)   { listeners.Store(service, s) }
func Unregister(service string, s *Store) { listeners.CompareAndDelete(service, s) }
func Update(service string, next *Scheme) {
	if store, ok := listeners.Load(service); ok {
		store.(*Store).Store(next)
	}
}

type incoming struct {
	net.Conn
	ready func() (net.Conn, error)
}

func Accept(c *tls.Conn, s *Store) net.Conn {
	return &incoming{Conn: c, ready: sync.OnceValues(func() (net.Conn, error) {
		if err := c.SetDeadline(time.Now().Add(10 * time.Second)); err != nil {
			return nil, err
		}
		if err := c.Handshake(); err != nil {
			return nil, err
		}
		return Handshake(c, s, true)
	})}
}

func (c *incoming) Read(b []byte) (int, error) {
	conn, err := c.ready()
	if err != nil {
		return 0, err
	}
	return conn.Read(b)
}

func (c *incoming) Write(b []byte) (int, error) {
	conn, err := c.ready()
	if err != nil {
		return 0, err
	}
	return conn.Write(b)
}
