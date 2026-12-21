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

type poolListener struct {
	net.Listener
	cfg    *tls.Config
	store  *Store
	ready  chan net.Conn
	ctx    context.Context
	cancel context.CancelFunc
	once   sync.Once
}

func ListenPool(ln net.Listener, cfg *tls.Config, store *Store) net.Listener {
	ctx, cancel := context.WithCancel(context.Background())
	l := &poolListener{Listener: ln, cfg: cfg, store: store, ready: make(chan net.Conn), ctx: ctx, cancel: cancel}
	go l.run()
	return l
}

func (l *poolListener) Close() error {
	var err error
	l.once.Do(func() { l.cancel(); err = l.Listener.Close() })
	return err
}

func (l *poolListener) Accept() (net.Conn, error) {
	select {
	case c := <-l.ready:
		return c, nil
	case <-l.ctx.Done():
		return nil, net.ErrClosed
	}
}

func (l *poolListener) run() {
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
				stop := context.AfterFunc(l.ctx, func() { raw.Close() })
				defer stop()
				defer raw.Close()
				l.serve(tls.Server(raw, l.cfg))
			}()
		default:
			raw.Close()
		}
	}
}

func (l *poolListener) serve(raw *tls.Conn) {
	if raw.SetDeadline(time.Now().Add(openTimeout)) != nil || raw.Handshake() != nil {
		return
	}
	padded, err := Handshake(raw, l.store, true)
	if err != nil {
		return
	}
	mux, err := smux.Server(padded, smux.DefaultConfig())
	if err != nil {
		return
	}
	defer mux.Close()
	s := &session{mux: mux, raw: raw, scheme: padded.scheme, expires: time.Now().Add(sessionLifetime)}
	for first := true; s.valid(l.store); first = false {
		mux.SetDeadline(time.Now().Add(idleTimeout))
		stream, err := mux.AcceptStream()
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
		select {
		case l.ready <- c:
		case <-l.ctx.Done():
			return
		case <-time.After(openTimeout):
			return
		}
		select {
		case <-closed:
		case <-l.ctx.Done():
			return
		}
	}
}
