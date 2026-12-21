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

var listeners sync.Map

func Update(service string, next *Scheme) {
	if store, ok := listeners.Load(service); ok {
		store.(*Store).Store(next)
	}
}

type listener struct {
	service string
	pooled  bool
	net.Listener
	cfg    *tls.Config
	store  *Store
	ready  chan net.Conn
	ctx    context.Context
	cancel context.CancelFunc
	once   sync.Once
}

func Listen(ln net.Listener, cfg *tls.Config, service string, store *Store, pooled bool) net.Listener {
	listeners.Store(service, store)
	ctx, cancel := context.WithCancel(context.Background())
	l := &listener{Listener: ln, service: service, pooled: pooled, cfg: cfg, store: store, ready: make(chan net.Conn), ctx: ctx, cancel: cancel}
	go l.run()
	return l
}

func (l *listener) Close() error {
	var err error
	l.once.Do(func() {
		listeners.CompareAndDelete(l.service, l.store)
		l.cancel()
		err = l.Listener.Close()
	})
	return err
}

func (l *listener) Accept() (net.Conn, error) {
	select {
	case c := <-l.ready:
		return c, nil
	case <-l.ctx.Done():
		return nil, net.ErrClosed
	}
}

func (l *listener) run() {
	defer l.Close()
	slots := make(chan struct{}, 256)
	for {
		raw, err := l.Listener.Accept()
		if err != nil {
			return
		}
		select {
		case slots <- struct{}{}:
			go func() {
				defer func() { <-slots }()
				l.serve(tls.Server(raw, l.cfg))
			}()
		default:
			raw.Close()
		}
	}
}

func (l *listener) offer(c net.Conn) bool {
	select {
	case l.ready <- c:
		return true
	case <-l.ctx.Done():
	case <-time.After(openTimeout):
	}
	return false
}

func (l *listener) serve(raw *tls.Conn) {
	stop := context.AfterFunc(l.ctx, func() { raw.Close() })
	transferred := false
	defer func() {
		stop()
		if !transferred {
			raw.Close()
		}
	}()
	if raw.SetDeadline(time.Now().Add(openTimeout)) != nil || raw.Handshake() != nil {
		return
	}
	padded, err := handshake(raw, l.store, true)
	if err != nil {
		return
	}
	if !l.pooled {
		transferred = stop() && l.offer(padded)
		return
	}
	s, err := newSession(raw, padded, smux.Server)
	if err != nil {
		return
	}
	defer s.mux.Close()
	for first := true; s.valid(l.store); first = false {
		s.mux.SetDeadline(time.Now().Add(idleTimeout))
		stream, err := s.mux.AcceptStream()
		if err != nil {
			return
		}
		if !s.valid(l.store) {
			return
		}
		if !first {
			stream.SetDeadline(time.Now().Add(openTimeout))
			var request [1]byte
			if _, err := io.ReadFull(stream, request[:]); err != nil || request[0] != 1 {
				return
			}
			if l.cfg.VerifyConnection(raw.ConnectionState()) != nil || !s.valid(l.store) {
				return
			}
			if _, err := stream.Write([]byte{1}); err != nil {
				return
			}
			stream.SetDeadline(time.Time{})
		}
		closed := make(chan struct{})
		c := &Stream{Conn: stream, release: func(error) { close(closed) }}
		if !l.offer(c) {
			return
		}
		select {
		case <-closed:
		case <-l.ctx.Done():
			return
		}
	}
}
