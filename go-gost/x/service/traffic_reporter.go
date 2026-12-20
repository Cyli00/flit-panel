package service

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"github.com/go-gost/x/agent"
	"sync/atomic"
	"time"

	"github.com/go-gost/x/config"
)

var management atomic.Pointer[agent.Client]

func SetManagement(client *agent.Client) {
	management.Store(client)
}

// TrafficReportItem 流量报告项（压缩格式）
type TrafficReportItem struct {
	N string `json:"n"` // 服务名（name缩写）
	U int64  `json:"u"` // 上行流量（up缩写）
	D int64  `json:"d"` // 下行流量（down缩写）
}

func sendTrafficReport(ctx context.Context, item TrafficReportItem) (bool, error) {
	client := management.Load()
	if client == nil {
		return false, errors.New("未配置节点管理连接")
	}
	b, err := json.Marshal(item)
	if err == nil {
		err = client.Report(ctx, "/flow/upload", b)
	}
	return err == nil, err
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
			err = client.Report(ctx, "/flow/config", b)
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
