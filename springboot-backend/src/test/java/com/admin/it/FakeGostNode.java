package com.admin.it;

import com.admin.common.utils.AESCrypto;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * 测试用的假 gost 节点：通过 /system-info WebSocket 连上面板，
 * 记录面板下发的每条命令，并对所有命令回复 "OK"。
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

    public FakeGostNode(String secret) {
        this.secret = secret;
        this.crypto = AESCrypto.create(secret);
    }

    public void connect(int port) throws Exception {
        String url = "ws://127.0.0.1:" + port + "/system-info?type=1&secret=" + secret
                + "&version=test&http=0&tls=0&socks=0";
        session = new StandardWebSocketClient().doHandshake(this, url).get(10, TimeUnit.SECONDS);
        // 等面板把会话登记到 nodeSessions
        Thread.sleep(500);
    }

    public void close() throws Exception {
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
            return;
        }
        String type = json.getString("type");
        Object data = json.get("data");
        commands.add(new Command(type, data instanceof JSONObject ? (JSONObject) data : new JSONObject()));

        JSONObject reply = new JSONObject();
        reply.put("type", type + "Response");
        reply.put("requestId", requestId);
        reply.put("message", "OK");
        synchronized (this) {
            s.sendMessage(new TextMessage(reply.toJSONString()));
        }
    }
}
