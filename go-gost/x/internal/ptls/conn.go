package ptls

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/tls"
	"encoding/binary"
	"errors"
	"io"
	"math/big"
	"net"
	"sync"
	"time"
)

const (
	data byte = iota + 1
	padding
	hello
	update
)

var badFrame = errors.New("invalid ptls frame")

type conn struct {
	net.Conn
	scheme          *Scheme
	readMu, writeMu sync.Mutex
	pending         []byte
	packet          int
}

func size(seg segment) int {
	n, err := rand.Int(rand.Reader, big.NewInt(int64(seg.high-seg.low+1)))
	if err != nil {
		return seg.low
	}
	return seg.low + int(n.Int64())
}

func send(w io.Writer, kind byte, body []byte, target int) error {
	if len(body) > 65535 {
		return badFrame
	}
	n := 3 + len(body)
	if target-n < 3 {
		target = n
	}
	buf := make([]byte, target)
	buf[0] = kind
	binary.BigEndian.PutUint16(buf[1:], uint16(len(body)))
	copy(buf[3:], body)
	if target > n {
		buf[n] = padding
		binary.BigEndian.PutUint16(buf[n+1:], uint16(target-n-3))
		if _, err := rand.Read(buf[n+3:]); err != nil {
			return err
		}
	}
	written, err := w.Write(buf)
	if err == nil && written != target {
		return io.ErrShortWrite
	}
	return err
}

func receive(r io.Reader) (byte, []byte, error) {
	var head [3]byte
	if _, err := io.ReadFull(r, head[:]); err != nil {
		return 0, nil, err
	}
	n := int(binary.BigEndian.Uint16(head[1:]))
	if head[0] < data || head[0] > update || (head[0] == data && n == 0) || (head[0] != update && n > 16384) {
		return 0, nil, badFrame
	}
	b := make([]byte, n)
	_, err := io.ReadFull(r, b)
	return head[0], b, err
}

func Handshake(raw *tls.Conn, store *Store, server bool) (net.Conn, error) {
	state := raw.ConnectionState()
	if len(state.VerifiedChains) == 0 || !state.HandshakeComplete {
		return nil, badFrame
	}
	binding, err := state.ExportKeyingMaterial("EXPORTER-flit-ptls-v1", nil, 32)
	if err != nil {
		return nil, err
	}
	scheme := store.Load()
	if scheme == nil {
		return nil, invalid
	}
	if server {
		if err = raw.SetDeadline(time.Now().Add(8 * time.Second)); err != nil {
			return nil, err
		}
		defer raw.SetDeadline(time.Time{})
	}
	if server {
		kind, b, err := receive(raw)
		if err != nil {
			return nil, err
		}
		if kind != hello || len(b) != 64 || !hmac.Equal(b[:32], binding) {
			return nil, badFrame
		}
		if string(b[32:]) != scheme.Digest {
			err = send(raw, update, []byte(scheme.Text), 0)
		} else {
			err = send(raw, hello, nil, size(scheme.rules[0][0]))
		}
		if err != nil {
			return nil, err
		}
	} else {
		if err = send(raw, hello, append(binding, scheme.Digest...), size(scheme.rules[0][0])); err != nil {
			return nil, err
		}
		kind, b, err := receive(raw)
		if err != nil {
			return nil, err
		}
		if kind == update {
			next, err := Parse(string(b))
			if err != nil {
				return nil, err
			}
			store.CompareAndSwap(scheme, next)
			scheme = next
		} else if kind != hello || len(b) != 0 {
			return nil, badFrame
		}
	}
	return &conn{Conn: raw, scheme: scheme, packet: 1}, nil
}

func (c *conn) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	c.readMu.Lock()
	defer c.readMu.Unlock()
	for count := 0; len(c.pending) == 0; count++ {
		if count > 4096 {
			return 0, badFrame
		}
		kind, b, err := receive(c.Conn)
		if err != nil {
			return 0, err
		}
		if kind == padding {
			continue
		}
		if kind != data {
			return 0, badFrame
		}
		c.pending = b
	}
	n := copy(p, c.pending)
	c.pending = c.pending[n:]
	return n, nil
}

func (c *conn) Write(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	written := 0
	if c.packet < c.scheme.stop {
		rule := c.scheme.rules[c.packet]
		c.packet++
		for _, seg := range rule {
			if seg.low == 0 {
				if len(p) == 0 {
					break
				}
				continue
			}
			target := max(4, size(seg))
			if len(p) == 0 {
				b := make([]byte, target-3)
				if _, err := rand.Read(b); err != nil {
					return written, err
				}
				if err := send(c.Conn, padding, b, 0); err != nil {
					return written, err
				}
				continue
			}
			n := min(len(p), target-3)
			if err := send(c.Conn, data, p[:n], target); err != nil {
				return written, err
			}
			p = p[n:]
			written += n
		}
	}
	for len(p) > 0 {
		n := min(len(p), 16381)
		if err := send(c.Conn, data, p[:n], 0); err != nil {
			return written, err
		}
		written += n
		p = p[n:]
	}
	return written, nil
}
