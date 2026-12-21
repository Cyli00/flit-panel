package com.admin.common.utils;

import com.admin.agent.AgentEnrollment;
import com.admin.agent.AgentIdentity;
import com.admin.common.dto.GostDto;
import com.admin.entity.Node;
import com.admin.mapper.NodeMapper;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.SubProtocolCapable;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Slf4j
public class WebSocketServer extends TextWebSocketHandler implements SubProtocolCapable {
    private record PendingCommand(String sessionId, String responseType, CompletableFuture<GostDto> result) {}

    private static final Map<Long, WebSocketSession> nodeSessions = new ConcurrentHashMap<>();
    private static final Map<String, PendingCommand> pendingRequests = new ConcurrentHashMap<>();
    private static final Semaphore commandSlots = new Semaphore(512);
    private final ThreadPoolExecutor inboundWorkers = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), Thread.ofPlatform().name("inbound-", 0).factory());

    private record Protocols(int http, int tls, int socks) {}

    private static final class InboundSync {
        final AtomicBoolean queued = new AtomicBoolean();
        volatile int remaining = 3;
        Protocols applied;

        InboundSync(Map<String, Object> attributes) {
            applied = new Protocols(Integer.parseInt((String) attributes.get("http")),
                    Integer.parseInt((String) attributes.get("tls")), Integer.parseInt((String) attributes.get("socks")));
        }
    }

    private final Set<WebSocketSession> monitors = ConcurrentHashMap.newKeySet();

    @Resource
    private AgentEnrollment enrollment;
    @Resource
    private NodeMapper nodes;
    @Resource
    private com.admin.service.NodeTraffic traffic;
    @Resource
    private TokenAuthChecker tokenAuthChecker;
    @Resource
    private com.admin.service.PaddingPolicies padding;
    @Value("${ws-token-recheck-ms:30000}")
    private long recheckMs;

    @Override
    public List<String> getSubProtocols() {
        return List.of(AdminSocketTickets.PROTOCOL);
    }

    private static AgentIdentity identity(WebSocketSession session) {
        return (AgentIdentity) session.getAttributes().get(AgentIdentity.ATTRIBUTE);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws IOException {
        var attributes = session.getAttributes();
        AgentIdentity agent = identity(session);
        if (agent == null) {
            if (!"0".equals(attributes.get("type")) || !authorized(session, true)) {
                close(session);
                return;
            }
            monitors.add(session);
            return;
        }

        WebSocketSession previous;
        boolean enrolled;
        synchronized (enrollment) {
            enrolled = !agent.legacy() && !enrollment.active(agent);
            if (!enrollment.activate(agent)) {
                close(session);
                return;
            }
            UpdateWrapper<Node> online = forNode(agent)
                    .set("status", 1).set("version", attributes.get("nodeVersion"));
            if (nodes.update(null, online) != 1) {
                close(session);
                return;
            }
            attributes.put("inbound", new InboundSync(attributes));
            if (!agent.legacy() && Boolean.TRUE.equals(attributes.get("clockProbe"))) {
                attributes.put("clock", new NodeClock());
            }
            synchronized (session) {
                previous = nodeSessions.put(agent.nodeId(), session);
                if (!agent.legacy()) send(session, "{\"type\":\"ready\"}");
            }
        }
        if (previous != null) {
            close(previous);
        }
        enqueueInbound(agent.nodeId(), session);
        if (supportsPadding(agent.nodeId())) padding.reconnect(agent.nodeId());
        broadcast(agent.nodeId(), "status", 1);
        broadcast(agent.nodeId(), "management", agent.legacy() ? "legacy" : "mtls",
                Map.of("version", attributes.get("nodeVersion"), "enrolled", enrolled));
    }

    @PreDestroy
    public void stopInboundWorkers() {
        inboundWorkers.shutdownNow();
    }

    @Scheduled(fixedDelay = 3000)
    public void retryInbound() {
        nodeSessions.forEach(this::enqueueInbound);
    }

    private void enqueueInbound(long id, WebSocketSession session) {
        InboundSync sync = (InboundSync) session.getAttributes().get("inbound");
        if (sync.remaining == 0 || !sync.queued.compareAndSet(false, true)) return;
        try {
            inboundWorkers.execute(() -> {
                try {
                    applyInbound(id, session, false);
                } finally {
                    sync.queued.set(false);
                }
            });
        } catch (RejectedExecutionException busy) {
            sync.queued.set(false);
        }
    }

    public boolean syncInbound(long id) {
        var session = nodeSessions.get(id);
        return session != null && applyInbound(id, session, true);
    }

    private boolean applyInbound(long id, WebSocketSession session, boolean edited) {
        InboundSync sync = (InboundSync) session.getAttributes().get("inbound");
        synchronized (sync) {
            if (session != nodeSessions.get(id) || !session.isOpen()) return false;
            if (edited) sync.remaining = 3;
            if (sync.remaining == 0) return true;
            sync.remaining--;
            try {
                Node node = nodes.selectById(id);
                if (node == null || !Objects.equals(node.getSecret(), identity(session).credential())) return false;
                Protocols desired = new Protocols(node.getHttp(), node.getTls(), node.getSocks());
                if (!desired.equals(sync.applied)) {
                    sync.applied = null;
                    var result = sendCommand(session, id, Map.of("http", desired.http(), "tls", desired.tls(),
                            "socks", desired.socks()), "SetProtocol");
                    if (!"OK".equals(result.getMsg()) || session != nodeSessions.get(id)) {
                        log.warn("节点 {} 未确认入站策略，剩余尝试次数 {}", id, sync.remaining);
                        return false;
                    }
                    sync.applied = desired;
                }
                sync.remaining = 0;
                return true;
            } catch (RuntimeException failure) {
                log.warn("节点 {} 入站策略同步失败", id, failure);
                return false;
            }
        }
    }

    private UpdateWrapper<Node> forNode(AgentIdentity agent) {
        return new UpdateWrapper<Node>().eq("id", agent.nodeId()).eq("secret", agent.credential());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        monitors.remove(session);
        AgentIdentity agent = identity(session);
        if (agent == null) {
            return;
        }
        pendingRequests.forEach((id, cmd) -> {
            if (cmd.sessionId().equals(session.getId()) && pendingRequests.remove(id, cmd)) {
                cmd.result().complete(error("节点连接已断开"));
            }
        });
        synchronized (enrollment) {
            if (!nodeSessions.remove(agent.nodeId(), session)) {
                return;
            }
            nodes.update(null, forNode(agent).set("status", 0));
        }
        broadcast(agent.nodeId(), "status", 0);
    }

    @Override
    public void handleTextMessage(WebSocketSession session, TextMessage message) throws IOException {
        AgentIdentity agent = identity(session);
        if (agent == null || !session.equals(nodeSessions.get(agent.nodeId()))
                || !Instant.now().isBefore(agent.expires())) {
            close(session);
            return;
        }
        try {
            long receivedAt = System.currentTimeMillis();
            long receivedTick = System.nanoTime();
            NodeClock clock = (NodeClock) session.getAttributes().get("clock");
            JSONObject payload = JSON.parseObject(agent.decode(message.getPayload()));
            if ("ClockProbeResponse".equals(payload.get("type"))) {
                if (clock != null) clock.accept(payload, receivedAt, receivedTick);
                return;
            }
            if (payload.containsKey("requestId")) {
                completeCommand(session, payload);
                return;
            }
            if (!(payload.get("memory_usage") instanceof Number)) {
                return;
            }
            if (agent.legacy()) {
                send(session, "{\"type\":\"call\"}");
            }
            JSONObject metrics = new JSONObject();
            for (String field : List.of("memory_usage", "cpu_usage", "uptime", "bytes_received", "bytes_transmitted")) {
                if (payload.get(field) instanceof Number value) {
                    metrics.put(field, value);
                }
            }
            if (clock != null) {
                var sample = clock.current(receivedTick);
                if (sample != null) metrics.put("clock", sample);
                String probe = clock.probe(System.currentTimeMillis(), System.nanoTime());
                if (probe != null) send(session, probe);
            }
            try {
                var monthly = traffic.record(agent, metrics, System.currentTimeMillis());
                if (monthly != null) metrics.put("monthlyTraffic", monthly);
            } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException |
                    ArithmeticException failure) {
                log.warn("节点 {} 月流量采样失败", agent.nodeId(), failure);
            }
            broadcast(agent.nodeId(), "info", metrics);
        } catch (RuntimeException e) {
            log.warn("节点 {} 消息无效，已断开", agent.nodeId());
            session.close(CloseStatus.BAD_DATA);
        }
    }

    private void completeCommand(WebSocketSession session, JSONObject response) {
        String requestId = response.getString("requestId");
        PendingCommand command = requestId == null ? null : pendingRequests.get(requestId);
        if (command == null || !command.sessionId().equals(session.getId())
                || !command.responseType().equals(response.getString("type"))) {
            return;
        }
        GostDto result = new GostDto();
        String message = response.getString("message");
        if (Boolean.FALSE.equals(response.get("success")) && "OK".equals(message)) {
            message = "节点执行失败";
        }
        result.setMsg(message == null ? "无响应消息" : message);
        result.setData(response.getJSONObject("data"));
        if (pendingRequests.remove(requestId, command)) {
            command.result().complete(result);
        }
    }

    private static void send(WebSocketSession session, String message) throws IOException {
        AgentIdentity agent = identity(session);
        if (agent != null && !Instant.now().isBefore(agent.expires())) {
            close(session);
            throw new IOException("节点凭据已过期");
        }
        synchronized (session) {
            session.sendMessage(new TextMessage(agent == null ? message : agent.encode(message)));
        }
    }

    public boolean revokeNode(long id) {
        WebSocketSession previous;
        synchronized (enrollment) {
            if (!enrollment.revoke(id)) return false;
            previous = nodeSessions.remove(id);
        }
        if (previous != null) close(previous);
        broadcast(id, "status", 0);
        broadcast(id, "management", "revoked");
        return true;
    }

    public void nodeDeleted(long id) {
        WebSocketSession previous = nodeSessions.remove(id);
        if (previous != null) close(previous);
        broadcast(id, "deleted", true);
    }

    private static void close(WebSocketSession session) {
        try {
            session.close(CloseStatus.POLICY_VIOLATION);
        } catch (IOException e) {
            log.warn("WebSocket 关闭失败", e);
        }
    }

    private boolean authorized(WebSocketSession session, boolean force) {
        var attrs = session.getAttributes();
        if (!(attrs.get("authToken") instanceof String token)) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (!force && attrs.get("authCheckedAt") instanceof Long last && now - last < recheckMs) {
            return true;
        }
        if (!tokenAuthChecker.isActive(token) || JwtUtil.getRoleIdFromToken(token) != 0) {
            return false;
        }
        attrs.put("authCheckedAt", now);
        return true;
    }

    @Scheduled(fixedDelayString = "${ws-session-sweep-ms:30000}")
    public void recheckSessions() {
        for (WebSocketSession session : monitors) {
            if (!authorized(session, true)) {
                monitors.remove(session);
                close(session);
            }
        }
        for (WebSocketSession session : nodeSessions.values()) {
            if (!enrollment.active(identity(session))) {
                close(session);
            }
        }
    }

    private void broadcast(long id, String type, Object data) {
        broadcast(id, type, data, Map.of());
    }

    private void broadcast(long id, String type, Object data, Map<String,Object> details) {
        var event = new JSONObject(details);
        event.put("id", Long.toString(id));
        event.put("type", type);
        event.put("data", data);
        String message = event.toJSONString();
        for (WebSocketSession session : monitors) {
            if (authorized(session, false)) {
                try {
                    send(session, message);
                    continue;
                } catch (IOException | IllegalStateException e) {
                    log.debug("监控连接写入失败", e);
                }
            }
            monitors.remove(session);
            close(session);
        }
    }

    private static GostDto error(String message) {
        GostDto result = new GostDto();
        result.setMsg(message);
        return result;
    }

    public static boolean connected(long nodeId) {
        var session = nodeSessions.get(nodeId);
        return session != null && session.isOpen();
    }

    public static boolean supportsPadding(Long nodeId) {
        return supportsPadding(nodeId, false);
    }

    public static boolean supportsPadding(Long nodeId, boolean reuse) {
        var session = nodeSessions.get(nodeId);
        return session != null && session.isOpen() && Boolean.TRUE.equals(session.getAttributes().get("ptls"))
                && (!reuse || Boolean.TRUE.equals(session.getAttributes().get("ptlsPool")));
    }

    public static GostDto send_msg(Long nodeId, Object msg, String type) {
        return sendCommand(nodeSessions.get(nodeId), nodeId, msg, type);
    }

    private static GostDto sendCommand(WebSocketSession session, Long nodeId, Object msg, String type) {
        if (session == null || !session.isOpen()) {
            return error("节点不在线");
        }
        if (!commandSlots.tryAcquire()) {
            return error("节点命令繁忙");
        }
        String id = UUID.randomUUID().toString();
        CompletableFuture<GostDto> future = new CompletableFuture<>();
        try {
            pendingRequests.put(id, new PendingCommand(session.getId(), type + "Response", future));
            send(session, JSON.toJSONString(Map.of("type", type, "data", msg, "requestId", id)));
            return future.get(10, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return error("等待响应超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error("操作已取消");
        } catch (Exception e) {
            log.warn("节点 {} 命令发送失败", nodeId, e);
            return error("发送消息失败");
        } finally {
            pendingRequests.remove(id);
            commandSlots.release();
        }
    }
}
