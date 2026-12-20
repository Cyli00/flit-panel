package agent_test

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/go-gost/x/agent"
)

func TestRejectInvalidInvitationBeforeChangingExistingIdentity(t *testing.T) {
	for _, tc := range []struct{ name, host, previous, want string }{
		{"fingerprint", "127.0.0.1:6367", "", "指纹"},
		{"pinned", "127.0.0.1:6367", "", "不一致"},
		{"host", "https://server:6367", "", "地址"},
		{"node", "127.0.0.1:6367", "previous", "不匹配"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			dir := t.TempDir()
			config := filepath.Join(dir, "config.json")
			original := []byte(`{"secret":"old-test-node","socks":1}`)
			if err := os.WriteFile(config, original, 0600); err != nil {
				t.Fatal(err)
			}
			previous := ""
			if tc.previous != "" {
				previous = config
			}
			invitation, err := json.Marshal(map[string]any{"nodeId": 1, "addr": tc.host, "ca": []byte("test"), "token": strings.Repeat("a", 43)})
			if err != nil {
				t.Fatal(err)
			}
			pin := ""
			if tc.name == "pinned" {
				pin = strings.Repeat("a", 64)
			}
			err = agent.Enroll(context.Background(), strings.NewReader(base64.StdEncoding.EncodeToString(invitation)), previous, config, pin)
			if err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("unexpected enrollment result: %v", err)
			}
			result, err := os.ReadFile(config)
			if err != nil || string(result) != string(original) {
				t.Fatal("existing identity changed")
			}
		})
	}
}

func TestNoAutomaticLegacyFallback(t *testing.T) {
	config := filepath.Join(t.TempDir(), "config.json")
	if err := os.WriteFile(config, []byte(`{"addr":"127.0.0.1:6365","secret":"test"}`), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := agent.Open(config); err == nil {
		t.Fatal("legacy identity unexpectedly accepted")
	}
}
