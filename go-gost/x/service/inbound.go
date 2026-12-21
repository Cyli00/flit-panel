package service

import (
	"bufio"
	"errors"
	"io"
	"net"
	"strings"
	"sync"
	"time"

	"github.com/go-gost/x/agent"
)

type inboundConn struct {
	net.Conn
	flags   agent.Protocols
	reader  *bufio.Reader
	mu      sync.Mutex
	checked bool
	err     error
}

func filterInbound(conn net.Conn, flags agent.Protocols) net.Conn {
	switch conn.RemoteAddr().Network() {
	case "udp", "udp4", "udp6":
		return conn
	}
	return &inboundConn{Conn: conn, flags: flags, reader: bufio.NewReaderSize(conn, 512)}
}

func (c *inboundConn) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if !c.checked {
		c.err = c.inspect()
		if err, ok := c.err.(net.Error); ok && err.Timeout() && c.reader.Buffered() == 0 {
			return 0, err
		}
		c.checked = true
		if c.err != nil && c.err != io.EOF {
			c.Close()
		}
	}
	if c.err != nil {
		return 0, c.err
	}
	return c.reader.Read(p)
}

func (c *inboundConn) inspect() error {
	var timer *time.Timer
	for size := 1; ; {
		data, err := c.reader.Peek(size)
		if err != nil {
			if err == io.EOF && len(data) > 0 {
				return io.ErrUnexpectedEOF
			}
			return err
		}
		block, next := c.classify(data)
		if block {
			return errors.New("connection blocked")
		}
		if next == 0 {
			return nil
		}
		if timer == nil && next > c.reader.Buffered() {
			timer = time.AfterFunc(5*time.Second, func() { c.Close() })
			defer timer.Stop()
		}
		size = next
	}
}

func (c *inboundConn) classify(data []byte) (block bool, need int) {
	switch data[0] {
	case 0x16:
		if c.flags.TLS == 0 || len(data) >= 2 && data[1] != 3 {
			return false, 0
		}
		if len(data) < 3 {
			return false, len(data) + 1
		}
		if data[2] < 1 || data[2] > 4 {
			return false, 0
		}
		if len(data) < 5 {
			return false, 5
		}
		return true, 0
	case 4, 5:
		if c.flags.Socks == 0 {
			return false, 0
		}
		if len(data) < 2 {
			return false, 2
		}
		if data[0] == 4 {
			if data[1] != 1 && data[1] != 2 {
				return false, 0
			}
			if len(data) < 8 {
				return false, 8
			}
			return true, 0
		}
		if count := 2 + int(data[1]); len(data) < count {
			return false, count
		}
		return data[1] > 0, 0
	}
	if c.flags.HTTP == 1 {
		for _, start := range [...]string{"GET ", "POST ", "PUT ", "DELETE ", "HEAD ", "OPTIONS ", "PATCH ", "CONNECT ", "TRACE ", "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"} {
			if strings.HasPrefix(start, string(data)) {
				if len(data) == len(start) {
					return true, 0
				}
				return false, len(data) + 1
			}
		}
	}
	return false, 0
}
