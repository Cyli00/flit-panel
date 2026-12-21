package ptls

import (
	"bytes"
	"io"
	"net"
	"testing"
	"time"
)

func TestRules(t *testing.T) {
	for _, bad := range []string{"", "stop=1\r\n0=1-2", "stop=2\n00=1-2", "stop=2\n0=4-8,4-8", "stop=1\n0=1-3\n1=2-3", "stop=2\n0=1-2\n1=1-2,c,c,1-3", "stop=1\n0=2-1", "stop=1\n0=1-2\n0=1-2", "stop=33\n0=4-9"} {
		if _, err := Parse(bad); err == nil {
			t.Fatal(bad)
		}
	}
}

func TestStream(t *testing.T) {
	s, err := Parse("stop=3\n0=80-90\n1=40-40,c,120-120\n2=8-8,60-60\n")
	if err != nil {
		t.Fatal(err)
	}
	left, right := net.Pipe()
	defer left.Close()
	defer right.Close()
	left.SetDeadline(time.Now().Add(3 * time.Second))
	right.SetDeadline(time.Now().Add(3 * time.Second))
	c := &conn{Conn: left, scheme: s, packet: 1}
	payload := bytes.Repeat([]byte("hello"), 20000)
	done := make(chan error, 1)
	go func() {
		for _, p := range [][]byte{[]byte("abc"), []byte("xy"), payload} {
			if _, err := c.Write(p); err != nil {
				done <- err
				return
			}
		}
		done <- nil
	}()
	first := make([]byte, 40+8+60)
	if _, err := io.ReadFull(right, first); err != nil {
		t.Fatal(err)
	}
	reader := bytes.NewReader(first)
	for _, kind := range []byte{data, padding, data, padding, padding} {
		k, _, err := receive(reader)
		if err != nil || kind != k {
			t.Fatal(k, err)
		}
	}
	got := make([]byte, len(payload))
	if _, err := io.ReadFull(&conn{Conn: right}, got); err != nil || !bytes.Equal(got, payload) {
		t.Fatal(err)
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}
