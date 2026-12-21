package socket

import (
	"encoding/json"
	"errors"
	"io"
	"maps"
	"os"
	"strings"
	"sync"

	"github.com/go-gost/x/agent"
	"github.com/go-gost/x/config"
	"github.com/go-gost/x/internal/ptls"
)

var commandLock sync.Mutex

func changePadding(data any) error {
	raw, err := json.Marshal(data)
	if err != nil {
		return err
	}
	var req struct {
		Service string `json:"service"`
		Scheme  string `json:"scheme"`
		Digest  string `json:"md5"`
	}
	if err = json.Unmarshal(raw, &req); err != nil {
		return err
	}
	name, valid := strings.CutSuffix(req.Service, "_tls")
	if !valid || !agent.ValidRelayService(name) {
		return errors.New("invalid service")
	}
	scheme, err := ptls.Parse(req.Scheme)
	if err != nil || scheme.Digest != req.Digest {
		return errors.New("invalid padding update")
	}
	return applyPadding(map[string]*ptls.Scheme{req.Service: scheme}, true)
}

func applyPadding(schemes map[string]*ptls.Scheme, persist bool) error {
	return config.OnUpdate(func(c *config.Config) error {
		next := *c
		next.Services = append([]*config.ServiceConfig(nil), c.Services...)
		found := 0
		changed := false
		for i, svc := range next.Services {
			if svc == nil || schemes[svc.Name] == nil || svc.Listener == nil || !ptls.IsProtocol(svc.Listener.Type) {
				continue
			}
			found++
			scheme := schemes[svc.Name]
			if svc.Listener.Metadata["scheme"] == scheme.Text {
				continue
			}
			copyService := *svc
			listener := *svc.Listener
			listener.Metadata = make(map[string]any)
			maps.Copy(listener.Metadata, svc.Listener.Metadata)
			listener.Metadata["scheme"] = scheme.Text
			copyService.Listener = &listener
			next.Services[i] = &copyService
			changed = true
		}
		if found != len(schemes) {
			return errors.New("missing ptls listener")
		}
		if persist && changed {
			b, err := json.MarshalIndent(&next, "", "  ")
			if err != nil {
				return err
			}
			if err = agent.AtomicWrite("gost.json", b); err != nil {
				return err
			}
		}
		c.Services = next.Services
		for name, scheme := range schemes {
			ptls.Update(name, scheme)
		}
		return nil
	})
}

func ReloadPadding(fallback func() error) error {
	commandLock.Lock()
	defer commandLock.Unlock()
	expected := make(map[string]bool)
	for _, svc := range config.Global().Services {
		if svc != nil && svc.Listener != nil && ptls.IsProtocol(svc.Listener.Type) {
			expected[svc.Name] = true
		}
	}
	if len(expected) == 0 {
		return fallback()
	}
	f, err := os.Open("gost.json")
	if err != nil {
		return err
	}
	defer f.Close()
	raw, err := io.ReadAll(io.LimitReader(f, (32<<20)+1))
	if err != nil {
		return err
	}
	var saved config.Config
	if len(raw) > 32<<20 || json.Unmarshal(raw, &saved) != nil {
		return errors.New("invalid gost.json")
	}
	schemes := make(map[string]*ptls.Scheme)
	for _, svc := range saved.Services {
		if svc == nil || !expected[svc.Name] || svc.Listener == nil || !ptls.IsProtocol(svc.Listener.Type) {
			continue
		}
		text, _ := svc.Listener.Metadata["scheme"].(string)
		scheme, err := ptls.Parse(text)
		if err != nil || schemes[svc.Name] != nil {
			return errors.New("invalid padding configuration")
		}
		schemes[svc.Name] = scheme
	}
	if len(expected) != len(schemes) {
		return errors.New("incomplete padding configuration")
	}
	return applyPadding(schemes, false)
}
