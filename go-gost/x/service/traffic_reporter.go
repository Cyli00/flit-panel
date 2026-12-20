package service

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"sync/atomic"
	"time"

	"github.com/go-gost/core/observer/stats"
	"github.com/go-gost/x/agent"
	"github.com/go-gost/x/config"
	xstats "github.com/go-gost/x/observer/stats"
)

var management atomic.Pointer[agent.Client]

func SetManagement(client *agent.Client) {
	management.Store(client)
}

type trafficReport struct {
	N     string `json:"n"`
	U     uint64 `json:"u"`
	D     uint64 `json:"d"`
	Batch string `json:"batch"`
	After string `json:"after,omitempty"`
}

type trafficReporter struct {
	pending *trafficReport
	cursor  string
	backoff time.Duration
	retryAt time.Time
}

func (r *trafficReporter) flush(ctx context.Context, now time.Time, name string, st *xstats.Stats, send func(context.Context, []byte) (string, error)) error {
	if now.Before(r.retryAt) {
		return nil
	}
	if r.pending == nil {
		input, output := st.TakeTraffic()
		if input == 0 && output == 0 {
			return nil
		}
		var nonce [16]byte
		if _, err := rand.Read(nonce[:]); err != nil {
			st.Add(stats.KindInputBytes, int64(input))
			st.Add(stats.KindOutputBytes, int64(output))
			return err
		}
		r.pending = &trafficReport{N: name, U: output, D: input, Batch: hex.EncodeToString(nonce[:]), After: r.cursor}
	}
	err := r.attempt(ctx, send)
	if err != nil {
		r.backoff = min(time.Minute, max(5*time.Second, 2*r.backoff))
		r.retryAt = now.Add(r.backoff)
		return err
	}
	r.cursor = r.pending.Batch
	r.pending = nil
	r.backoff = 0
	return nil
}

func (r *trafficReporter) attempt(ctx context.Context, send func(context.Context, []byte) (string, error)) error {
	for {
		b, err := json.Marshal(r.pending)
		if err != nil {
			return err
		}
		cursor, err := send(ctx, b)
		if err != nil || cursor == "" {
			return err
		}
		if r.pending.After != "" {
			return errors.New("流量批次不同步")
		}
		r.pending.After = cursor
	}
}

func StartConfigReporter(ctx context.Context) {
	client := management.Load()
	if client == nil {
		return
	}
	ticker := time.NewTicker(10 * time.Minute)
	defer ticker.Stop()
	for {
		b, err := getConfigData()
		if err == nil {
			err = client.ReportConfig(ctx, b)
		}
		if err != nil {
			fmt.Println("节点配置上报失败", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

type inventoryItem struct {
	Name string `json:"name"`
}

func getConfigData() ([]byte, error) {
	inventory := map[string][]inventoryItem{"services": {}, "chains": {}, "limiters": {}}
	err := config.OnUpdate(func(c *config.Config) error {
		for _, svc := range c.Services {
			if svc != nil {
				inventory["services"] = append(inventory["services"], inventoryItem{svc.Name})
			}
		}
		for _, chain := range c.Chains {
			if chain != nil {
				inventory["chains"] = append(inventory["chains"], inventoryItem{chain.Name})
			}
		}
		for _, limiter := range c.Limiters {
			if limiter != nil {
				inventory["limiters"] = append(inventory["limiters"], inventoryItem{limiter.Name})
			}
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return json.Marshal(inventory)
}
