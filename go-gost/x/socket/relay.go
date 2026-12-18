package socket

import (
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"strings"

	"github.com/go-gost/x/agent"
	"github.com/go-gost/x/config"
	parser "github.com/go-gost/x/config/parsing/service"
	"github.com/go-gost/x/registry"
)

type relayChange struct {
	Names []string `json:"names"`
	From  string   `json:"from"`
	To    string   `json:"to"`
	Exit  bool     `json:"exit"`
}

var relayProfile = regexp.MustCompile(`^(flit-tls|tls|wss|tcp|mtls|mwss|mtcp|quic)$`)

func baseServiceName(name, suffix string) string {
	if base, ok := strings.CutSuffix(name, suffix); ok {
		return base
	}
	return ""
}

func switchRelay(data any) error {
	b, err := json.Marshal(data)
	if err != nil {
		return err
	}
	var req relayChange
	if err = json.Unmarshal(b, &req); err != nil {
		return err
	}
	if len(req.Names) == 0 || len(req.Names) > 64 || !relayProfile.MatchString(req.From) || !relayProfile.MatchString(req.To) ||
		req.From == req.To || (req.From != agent.RelayProtocol && req.To != agent.RelayProtocol) {
		return errors.New("无效的隧道切换请求")
	}
	wanted := make(map[string]bool, len(req.Names))
	for _, name := range req.Names {
		if !agent.ValidRelayService(name) || wanted[name] {
			return errors.New("无效的隧道服务名")
		}
		wanted[name] = true
	}
	type relayStep struct {
		apply func() error
		undo  func() error
	}
	steps := make([]relayStep, 0, len(req.Names))
	cfg := config.Global()
	if req.Exit {
		for _, svc := range cfg.Services {
			if svc == nil || !wanted[baseServiceName(svc.Name, "_tls")] {
				continue
			}
			delete(wanted, baseServiceName(svc.Name, "_tls"))
			if svc.Handler == nil || svc.Handler.Type != "relay" || svc.Listener == nil {
				return errors.New("出口不是转发服务")
			}
			if svc.Listener.Type == req.To {
				continue
			}
			if svc.Listener.Type != req.From {
				return errors.New("出口协议和面板记录不一致")
			}
			updated := *svc
			listener := *svc.Listener
			listener.Type = req.To
			updated.Listener = &listener
			steps = append(steps, relayStep{
				apply: func() error { return replaceRelayService(svc, &updated) },
				undo:  func() error { return replaceRelayService(&updated, svc) },
			})
		}
	} else {
		for _, chain := range cfg.Chains {
			if chain == nil || !wanted[baseServiceName(chain.Name, "_chains")] {
				continue
			}
			name := baseServiceName(chain.Name, "_chains")
			delete(wanted, name)
			if len(chain.Hops) != 1 || chain.Hops[0] == nil || len(chain.Hops[0].Nodes) != 1 || chain.Hops[0].Nodes[0] == nil {
				return errors.New("需要单跳转发链")
			}
			hop := *chain.Hops[0]
			node := *hop.Nodes[0]
			if node.Name != "node-"+name || node.Connector == nil || node.Connector.Type != "relay" || node.Dialer == nil {
				return errors.New("入口转发链和面板记录不一致")
			}
			if node.Dialer.Type == req.To {
				continue
			}
			if node.Dialer.Type != req.From {
				return errors.New("入口协议和面板记录不一致")
			}
			dialer := *node.Dialer
			dialer.Type = req.To
			node.Dialer = &dialer
			hop.Nodes = []*config.NodeConfig{&node}
			next := *chain
			next.Hops = []*config.HopConfig{&hop}
			steps = append(steps, relayStep{
				apply: func() error { return updateChain(updateChainRequest{Chain: next.Name, Data: next}) },
				undo:  func() error { return updateChain(updateChainRequest{Chain: chain.Name, Data: *chain}) },
			})
		}
	}
	if len(wanted) > 0 {
		return fmt.Errorf("节点缺少 %d 项隧道配置", len(wanted))
	}
	rollback := func(count int, err error) error {
		for i := count - 1; i >= 0; i-- {
			err = errors.Join(err, steps[i].undo())
		}
		return err
	}
	for i, step := range steps {
		if err := step.apply(); err != nil {
			return rollback(i, err)
		}
	}
	if err := saveConfig(); err != nil {
		return rollback(len(steps), err)
	}
	return nil
}

func replaceRelayService(previous, next *config.ServiceConfig) error {
	services := registry.ServiceRegistry()
	if !services.IsRegistered(previous.Name) {
		return errors.New("出口服务未注册")
	}
	if previous.Metadata["paused"] != true {
		services.Unregister(previous.Name)
		if err := startRelayService(next); err != nil {
			return errors.Join(err, startRelayService(previous))
		}
	}
	return config.OnUpdate(func(c *config.Config) error {
		for i, svc := range c.Services {
			if svc == previous {
				c.Services[i] = next
				return nil
			}
		}
		return errors.New("出口服务已变化")
	})
}

func startRelayService(svc *config.ServiceConfig) error {
	server, err := parser.ParseService(svc)
	if err != nil {
		return err
	}
	if err = registry.ServiceRegistry().Register(svc.Name, server); err != nil {
		server.Close()
		return err
	}
	go server.Serve()
	return nil
}
