package mux

import (
	"net"
	"testing"
	"time"

	"github.com/go-gost/x/logger"
)

func TestListenerCloseInvalidatesClientSession(t *testing.T) {
	local, remote := net.Pipe()
	defer local.Close()
	defer remote.Close()
	deadline := time.Now().Add(3 * time.Second)
	local.SetDeadline(deadline)
	remote.SetDeadline(deadline)
	var server ServerSessions
	defer server.Close()
	queue := make(chan net.Conn, 1)
	go server.Serve(remote, nil, queue, logger.Nop())
	client, err := ClientSession(local, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	stream, err := client.GetConn()
	if err != nil {
		t.Fatal(err)
	}
	defer stream.Close()
	select {
	case <-queue:
	case <-time.After(time.Until(deadline)):
		t.Fatal("no stream received")
	}
	server.Close()
	for !client.IsClosed() {
		if time.Now().After(deadline) {
			t.Fatal("closed listener still has a reusable client session")
		}
		time.Sleep(time.Millisecond)
	}
	if _, err := client.GetConn(); err == nil {
		t.Fatal("opened a new stream on a closed listener")
	}
}
