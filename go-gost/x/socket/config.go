package socket

import (
	"encoding/json"
	"github.com/go-gost/x/agent"
	"github.com/go-gost/x/config"
)

func saveConfig() error {
	var data []byte
	err := config.OnUpdate(func(current *config.Config) error {
		var marshalErr error
		data, marshalErr = json.MarshalIndent(current, "", "  ")
		return marshalErr
	})
	if err != nil {
		return err
	}
	return agent.AtomicWrite("gost.json", data)
}
