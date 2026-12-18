package loader

import "net"

type pausedService string

func (s pausedService) Serve() error    { return nil }
func (s pausedService) Close() error    { return nil }
func (s pausedService) Addr() net.Addr  { return s }
func (s pausedService) Network() string { return "paused" }
func (s pausedService) String() string  { return string(s) }
