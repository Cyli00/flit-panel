package tls

import (
	"context"
	"crypto/tls"
	"net"
	"time"

	"github.com/go-gost/core/dialer"
	"github.com/go-gost/core/logger"
	md "github.com/go-gost/core/metadata"
	"github.com/go-gost/x/internal/ptls"
	"github.com/go-gost/x/registry"
)

func init() {
	registry.DialerRegistry().Register("tls", NewDialer)
	registry.DialerRegistry().Register(ptls.PoolProtocol, func(opts ...dialer.Option) dialer.Dialer {
		d := NewDialer(opts...).(*tlsDialer)
		d.scheme = new(ptls.Store)
		d.pool = new(ptls.Pool)
		return d
	})
	registry.DialerRegistry().Register(ptls.Protocol, func(opts ...dialer.Option) dialer.Dialer {
		d := NewDialer(opts...).(*tlsDialer)
		d.scheme = new(ptls.Store)
		return d
	})
}

type tlsDialer struct {
	pool    *ptls.Pool
	scheme  *ptls.Store
	md      metadata
	logger  logger.Logger
	options dialer.Options
}

func NewDialer(opts ...dialer.Option) dialer.Dialer {
	options := dialer.Options{}
	for _, opt := range opts {
		opt(&options)
	}

	return &tlsDialer{
		logger:  options.Logger,
		options: options,
	}
}

func (d *tlsDialer) Init(md md.Metadata) (err error) {
	if d.scheme != nil {
		text, _ := md.Get("scheme").(string)
		s, err := ptls.Parse(text)
		if err != nil {
			return err
		}
		d.scheme.Store(s)
	}
	if err := d.parseMetadata(md); err != nil {
		return err
	}
	if d.scheme != nil && d.md.handshakeTimeout <= 0 {
		d.md.handshakeTimeout = 10 * time.Second
	}
	return nil
}

func (d *tlsDialer) Dial(ctx context.Context, addr string, opts ...dialer.DialOption) (net.Conn, error) {
	if d.pool != nil {
		if c, err := d.pool.Reuse(ctx, addr, d.scheme, d.options.TLSConfig); err != nil || c != nil {
			return c, err
		}
	}
	var options dialer.DialOptions
	for _, opt := range opts {
		opt(&options)
	}

	conn, err := options.Dialer.Dial(ctx, "tcp", addr)
	if err != nil {
		d.logger.Error(err)
	}
	return conn, err
}

// Handshake implements dialer.Handshaker
func (d *tlsDialer) Handshake(ctx context.Context, conn net.Conn, options ...dialer.HandshakeOption) (net.Conn, error) {
	if _, reused := conn.(*ptls.Stream); d.pool != nil && reused {
		return conn, nil
	}
	if d.md.handshakeTimeout > 0 {
		conn.SetDeadline(time.Now().Add(d.md.handshakeTimeout))
		defer conn.SetDeadline(time.Time{})
	}

	tlsConn := tls.Client(conn, d.options.TLSConfig)
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		conn.Close()
		return nil, err
	}

	if d.pool != nil {
		stream, err := d.pool.Start(ctx, tlsConn, d.scheme)
		if err != nil {
			conn.Close()
		}
		return stream, err
	}
	if d.scheme != nil {
		padded, err := ptls.Handshake(tlsConn, d.scheme, false)
		if err != nil {
			conn.Close()
		}
		return padded, err
	}
	return tlsConn, nil
}
