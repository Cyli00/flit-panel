package service

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/go-gost/core/observer/stats"
	xstats "github.com/go-gost/x/observer/stats"
)

func TestReportRetransmitsOneSnapshotAndPreservesConcurrentTraffic(t *testing.T) {
	st := xstats.NewStats(false).(*xstats.Stats)
	st.Add(stats.KindInputBytes, 19)
	var calls []trafficReport
	previous := strings.Repeat("a", 32)
	send := func(ctx context.Context, b []byte) (string, error) {
		var report trafficReport
		if err := json.Unmarshal(b, &report); err != nil {
			t.Fatal(err)
		}
		calls = append(calls, report)
		switch len(calls) {
		case 1:
			return previous, nil
		case 2:
			st.Add(stats.KindInputBytes, 3)
			st.Add(stats.KindOutputBytes, 5)
			return "", errors.New("lost acknowledgement")
		}
		return "", nil
	}
	var reporter trafficReporter
	now := time.Now()
	run := func(delay time.Duration) error {
		return reporter.flush(context.Background(), now.Add(delay), "1_2_3_tcp", st, send)
	}
	if run(0) == nil || run(time.Second) != nil || len(calls) != 2 {
		t.Fatal("unexpected response to lost acknowledgement")
	}
	if run(time.Minute) != nil || run(2*time.Minute) != nil || run(3*time.Minute) != nil || len(calls) != 4 {
		t.Fatal(calls)
	}
	if calls[0].Batch == "" || calls[0].Batch != calls[1].Batch || calls[1].After != previous ||
		calls[1] != calls[2] || calls[2].D != 19 || calls[2].U != 0 ||
		calls[3].After != calls[2].Batch || calls[3].Batch == calls[2].Batch || calls[3].D != 3 || calls[3].U != 5 {
		t.Fatal(calls)
	}
}
