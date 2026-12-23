package main

import (
	"context"
	"net"
	"os"
	"strings"
	"time"
)

// Android 没有 /etc/resolv.conf，纯 Go (CGO_ENABLED=0) DNS 解析器默认回退到 127.0.0.1:53 导致失败。
// 启动时由 Android 端通过 TVCAM_DNS 环境变量传入当前网络 DNS（逗号分隔），并设置公共 DNS 兜底。
func init() {
	servers := parseTvCamDnsServers(os.Getenv("TVCAM_DNS"))
	if len(servers) == 0 {
		servers = []string{"223.5.5.5:53", "114.114.114.114:53", "8.8.8.8:53"}
	}

	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			dialer := &net.Dialer{Timeout: 4 * time.Second}
			var lastErr error
			for _, addr := range servers {
				conn, err := dialer.DialContext(ctx, network, addr)
				if err == nil {
					return conn, nil
				}
				lastErr = err
			}
			return nil, lastErr
		},
	}
}

func parseTvCamDnsServers(raw string) []string {
	var result []string
	for _, part := range strings.Split(raw, ",") {
		host := strings.TrimSpace(part)
		if host == "" {
			continue
		}
		if _, _, err := net.SplitHostPort(host); err == nil {
			result = append(result, host)
		} else {
			result = append(result, net.JoinHostPort(host, "53"))
		}
	}
	return result
}
