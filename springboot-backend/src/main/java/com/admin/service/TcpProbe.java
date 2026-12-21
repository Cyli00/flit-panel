package com.admin.service;

import com.admin.common.exception.RequestRejectedException;
import com.admin.common.utils.WebSocketServer;
import com.admin.entity.Node;
import com.alibaba.fastjson2.JSONObject;

import java.util.Map;

public record TcpProbe(long nodeId, String nodeName, String targetIp, int targetPort, String description,
                       boolean success, String message, double averageTime, double packetLoss, long timestamp) {
    public enum Mode {
        TUNNEL(4, 5000), FORWARD(2, 3000), HOP(1, 1200);

        private final int count;
        private final int timeout;

        Mode(int count, int timeout) {
            this.count = count;
            this.timeout = timeout;
        }

        public TcpProbe ping(Node source, String host, int port, String description) {
            if (host == null || host.isBlank() || port < 1 || port > 65535)
                throw new RequestRejectedException("无效的诊断目标");
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            var reply = WebSocketServer.send_msg(source.getId(),
                    Map.of("ip", host, "port", port, "count", count, "timeout", timeout), "TcpPing");
            JSONObject data = "OK".equals(reply.getMsg()) && reply.getData() instanceof JSONObject json ? json : null;
            if (data != null && Boolean.TRUE.equals(data.get("success"))
                    && data.get("averageTime") instanceof Number time && Double.isFinite(time.doubleValue()) && time.doubleValue() >= 0
                    && data.get("packetLoss") instanceof Number loss && loss.doubleValue() >= 0 && loss.doubleValue() <= 100) {
                return new TcpProbe(source.getId(), source.getName(), host, port, description, true,
                        "TCP连接成功", time.doubleValue(), loss.doubleValue(), System.currentTimeMillis());
            }
            String error = data == null ? reply.getMsg() : data.getString("errorMessage");
            if (this == HOP || error == null || error.isBlank() || "OK".equals(error)) error = "未确认 TCP 连通";
            return new TcpProbe(source.getId(), source.getName(), host, port, description, false,
                    error, -1, 100, System.currentTimeMillis());
        }
    }

    public TcpProbe hidden(int hop) {
        return new TcpProbe(0, "第 " + hop + " 组", "内部节点", 0, description, success,
                success ? message : "未确认 TCP 连通", averageTime, packetLoss, timestamp);
    }
}
