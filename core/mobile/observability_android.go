package mobile

import (
	"encoding/json"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"

	mihomoLog "github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

func encodeOutput(data any) string {
	encoded, err := json.Marshal(data)
	if err != nil {
		return "null"
	}
	return string(encoded)
}

func TrafficSummary() string {
	manager := statistic.DefaultManager
	up, down := manager.Now()
	upTotal, downTotal := manager.Total()
	count := 0
	manager.Range(func(statistic.Tracker) bool {
		count++
		return true
	})
	return encodeOutput(map[string]int64{
		"upBps": up, "downBps": down, "upTotal": upTotal, "downTotal": downTotal, "connectionCount": int64(count),
	})
}

type connectionInfo struct {
	ID       string   `json:"id"`
	Network  string   `json:"network"`
	Target   string   `json:"target"`
	Rule     string   `json:"rule"`
	Chains   []string `json:"chains"`
	Channel  string   `json:"channel"`
	Upload   int64    `json:"upload"`
	Download int64    `json:"download"`
	Start    int64    `json:"startTime"`
}

func ConnectionsSnapshot() string {
	rows := make([]connectionInfo, 0)
	statistic.DefaultManager.Range(func(tracker statistic.Tracker) bool {
		info := tracker.Info()
		if info.Metadata == nil {
			return true
		}
		channel := "proxy"
		if slices.Contains(info.Chain, tailnetProxy) {
			channel = "tailnet"
		} else if info.Chain.Last() == "DIRECT" {
			channel = "direct"
		}
		rows = append(rows, connectionInfo{
			ID: tracker.ID(), Network: info.Metadata.NetWork.String(), Target: info.Metadata.RemoteAddress(),
			Rule:   strings.Trim(strings.Join([]string{info.Rule, info.RulePayload}, " "), " "),
			Chains: slices.Clone(info.Chain), Channel: channel, Upload: info.UploadTotal.Load(),
			Download: info.DownloadTotal.Load(), Start: info.Start.UnixMilli(),
		})
		return true
	})
	return encodeOutput(rows)
}

func CloseConnection(id string) bool {
	tracker := statistic.DefaultManager.Get(id)
	return tracker != nil && tracker.Close() == nil
}

func CloseAllConnections() int {
	closed := 0
	statistic.DefaultManager.Range(func(tracker statistic.Tracker) bool {
		if tracker.Close() == nil {
			closed++
		}
		return true
	})
	return closed
}

type logEntry struct {
	Sequence int64  `json:"seq"`
	Time     int64  `json:"time"`
	Level    string `json:"level"`
	Source   string `json:"source"`
	Message  string `json:"message"`
}

var logs struct {
	sync.Mutex
	cursor int64
	count  int
	buffer [300]logEntry
}

var sensitiveLog = regexp.MustCompile(`(?i)https?://\S+|tskey-[\w-]+|(authorization|auth-key|token|password|secret)[=:]\s*\S+`)

func init() {
	subscription := mihomoLog.Subscribe()
	go func() {
		for event := range subscription {
			if event.LogLevel < mihomoLog.INFO {
				continue
			}
			source := "mihomo"
			if strings.Contains(event.Payload, "[Tailscale]") {
				source = "tailscale"
			}
			message := sensitiveLog.ReplaceAllString(event.Payload, "[redacted]")
			logs.Lock()
			logs.cursor++
			logs.buffer[(logs.cursor-1)%int64(len(logs.buffer))] = logEntry{
				logs.cursor, time.Now().UnixMilli(), event.Type(), source, message,
			}
			logs.count = min(logs.count+1, len(logs.buffer))
			logs.Unlock()
		}
	}()
}

func ReadLogs(after int64) string {
	logs.Lock()
	start := max(logs.cursor-int64(logs.count), after)
	rows := make([]logEntry, 0)
	for index := start; index < logs.cursor; index++ {
		rows = append(rows, logs.buffer[index%int64(len(logs.buffer))])
	}
	logs.Unlock()
	return encodeOutput(rows)
}

func ClearLogs() {
	logs.Lock()
	clear(logs.buffer[:])
	logs.count = 0
	logs.Unlock()
}
