package com.admin.it;

import com.admin.common.utils.AESCrypto;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 测试用的假 gost 节点：通过 /system-info WebSocket 连上面板，
 * 记录面板下发的每条命令，并对所有命令回复 "OK"。
 * 可以让下一条某类命令的回复延迟（模拟网络延迟），或让某类命令一直回复失败（模拟节点执行失败）。
 * 不连接任何真实节点或服务器。
 */
public class FakeGostNode extends TextWebSocketHandler {

    public static class Command {
        public final String type;
        public final JSONObject data;

        Command(String type, JSONObject data) {
            this.type = type;
            this.data = data;
        }
    }

    private final String secret;
    private final AESCrypto crypto;
    private final List<Command> commands = new CopyOnWriteArrayList<>();
    private WebSocketSession session;
    private final CountDownLatch acknowledged = new CountDownLatch(1);
    private final Map<String, Long> delayNext = new ConcurrentHashMap<>();
    private final Map<String, CountDownLatch> delayedArrived = new ConcurrentHashMap<>();
    private final Map<String, String> failWith = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    /** 下一条 type 命令延迟 ms 毫秒再回复；返回的 latch 在这条命令到达时归零 */
    public CountDownLatch delayNext(String type, long ms) {
        CountDownLatch latch = new CountDownLatch(1);
        delayedArrived.put(type, latch);
        delayNext.put(type, ms);
        return latch;
    }

    /** 之后所有 type 命令都回复 message 而不是 OK */
    public void failAll(String type, String message) {
        failWith.put(type, message);
    }

    /** 以节点身份主动发一条消息（不带 requestId，面板会转发给管理端连接） */
    private String encrypt(String text) {
        return JSON.toJSONString(Map.of("encrypted", true, "data", crypto.encrypt(text)));
    }

    public void sendRaw(String text) throws Exception {
        synchronized (this) {
            session.sendMessage(new TextMessage(encrypt(text)));
        }
    }

    public FakeGostNode(String secret) {
        this.secret = secret;
        this.crypto = AESCrypto.create(secret);
    }

    public void connect(int port) throws Exception {
        String url = "ws://127.0.0.1:" + port + "/system-info?type=1&secret=" + secret
                + "&version=test&http=0&tls=0&socks=0";
        session = new StandardWebSocketClient().doHandshake(this, url).get(10, TimeUnit.SECONDS);
        sendRaw("{\"memory_usage\":0}");
        if (!acknowledged.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("未收到面板的心跳响应");
        }
    }

    public void close() throws Exception {
        scheduler.shutdownNow();
        if (session != null && session.isOpen()) {
            session.close();
        }
    }

    public List<Command> commands() {
        return commands;
    }

    public void clear() {
        commands.clear();
    }

    @Override
    protected void handleTextMessage(WebSocketSession s, TextMessage message) throws Exception {
        String payload = message.getPayload();
        JSONObject json = JSON.parseObject(payload);
        if (json.getBooleanValue("encrypted")) {
            json = JSON.parseObject(crypto.decryptString(json.getString("data")));
        }
        String requestId = json.getString("requestId");
        if (requestId == null) {
            if ("call".equals(json.getString("type"))) acknowledged.countDown();
            return;
        }
        String type = json.getString("type");
        Object data = json.get("data");
        commands.add(new Command(type, data instanceof JSONObject ? (JSONObject) data : new JSONObject()));

        JSONObject reply = new JSONObject();
        reply.put("type", type + "Response");
        reply.put("requestId", requestId);
        reply.put("message", failWith.getOrDefault(type, "OK"));
        String text = encrypt(reply.toJSONString());

        Long delay = delayNext.remove(type);
        if (delay != null) {
            CountDownLatch latch = delayedArrived.remove(type);
            if (latch != null) latch.countDown();
            // 另起线程延迟回复，不挡住后面其他命令的处理
            scheduler.schedule(() -> {
                try {
                    synchronized (this) {
                        s.sendMessage(new TextMessage(text));
                    }
                } catch (Exception ignored) {
                }
            }, delay, TimeUnit.MILLISECONDS);
            return;
        }
        synchronized (this) {
            s.sendMessage(new TextMessage(text));
        }
    }
}
