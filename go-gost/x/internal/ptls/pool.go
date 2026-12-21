package ptls

import (
	"context"
	"crypto/tls"
	"io"
	"net"
	"sync"
	"time"

	"github.com/xtaci/smux"
)

const (
	maxIdle         = 4
	idleTimeout     = 30 * time.Second
	sessionLifetime = 5 * time.Minute
	openTimeout     = 10 * time.Second
)

type session struct {
	mux     *smux.Session
	raw     *tls.Conn
	scheme  *Scheme
	expires time.Time
	addr    string
	timer   *time.Timer
}

func newSession(raw *tls.Conn, padded *conn, open func(io.ReadWriteCloser, *smux.Config) (*smux.Session, error)) (*session, error) {
	mux, err := open(padded, smux.DefaultConfig())
	if err != nil {
		return nil, err
	}
	return &session{mux: mux, raw: raw, scheme: padded.scheme, expires: time.Now().Add(sessionLifetime), addr: raw.RemoteAddr().String()}, nil
}

func (s *session) valid(store *Store) bool {
	return !s.mux.IsClosed() && time.Now().Before(s.expires) && store.Load().Digest == s.scheme.Digest
}

type Pool struct {
	mu   sync.Mutex
	idle []*session
}

func (p *Pool) take(addr string) *session {
	p.mu.Lock()
	defer p.mu.Unlock()
	for i := len(p.idle) - 1; i >= 0; i-- {
		s := p.idle[i]
		if s.addr != addr {
			continue
		}
		p.idle = append(p.idle[:i], p.idle[i+1:]...)
		if s.timer.Stop() {
			return s
		}
	}
	return nil
}

func (p *Pool) put(s *session) {
	p.mu.Lock()
	if len(p.idle) >= maxIdle || s.mux.IsClosed() || !time.Now().Before(s.expires) {
		p.mu.Unlock()
		s.mux.Close()
		return
	}
	p.idle = append(p.idle, s)
	s.timer = time.AfterFunc(min(idleTimeout, time.Until(s.expires)), func() {
		p.mu.Lock()
		for i, c := range p.idle {
			if c == s {
				p.idle = append(p.idle[:i], p.idle[i+1:]...)
				break
			}
		}
		p.mu.Unlock()
		s.mux.Close()
	})
	p.mu.Unlock()
}

type Stream struct {
	net.Conn
	once    sync.Once
	release func(error)
	err     error
}

func (s *Stream) Close() error {
	s.once.Do(func() {
		s.err = s.Conn.Close()
		s.release(s.err)
	})
	return s.err
}

func (p *Pool) checkout(s *session, stream net.Conn) *Stream {
	return &Stream{Conn: stream, release: func(err error) {
		if err != nil {
			s.mux.Close()
			return
		}
		p.put(s)
	}}
}

func Client(ctx context.Context, raw *tls.Conn, store *Store, pool *Pool) (net.Conn, error) {
	padded, err := handshake(raw, store, false)
	if err != nil {
		return nil, err
	}
	if pool == nil {
		return padded, nil
	}
	s, err := newSession(raw, padded, smux.Client)
	if err != nil {
		return nil, err
	}
	stop := context.AfterFunc(ctx, func() { s.mux.Close() })
	stream, err := s.mux.OpenStream()
	if !stop() || err != nil {
		s.mux.Close()
		if err != nil {
			return nil, err
		}
		return nil, ctx.Err()
	}
	return pool.checkout(s, stream), nil
}

func (p *Pool) Reuse(ctx context.Context, addr string, store *Store, cfg *tls.Config) (net.Conn, error) {
	s := p.take(addr)
	if s == nil {
		return nil, nil
	}
	if !s.valid(store) {
		s.mux.Close()
		return nil, nil
	}
	ctx, cancel := context.WithTimeout(ctx, openTimeout)
	defer cancel()
	stop := context.AfterFunc(ctx, func() { s.mux.Close() })
	defer stop()
	stream, err := s.mux.OpenStream()
	if err == nil {
		_, err = stream.Write([]byte{1})
	}
	if err == nil {
		if check := cfg.VerifyConnection(s.raw.ConnectionState()); check != nil {
			s.mux.Close()
			return nil, check
		}
	}
	var ready [1]byte
	if err == nil {
		_, err = io.ReadFull(stream, ready[:])
	}
	if !stop() || err != nil || ready[0] != 1 || !s.valid(store) {
		s.mux.Close()
		return nil, ctx.Err()
	}
	return p.checkout(s, stream), nil
}
