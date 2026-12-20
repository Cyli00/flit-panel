package com.admin.agent;

import com.admin.common.utils.AESCrypto;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import java.time.Instant;

public record AgentIdentity(long nodeId, String credential, Instant expires) {
    public static final String ATTRIBUTE = "flitAgent";

    @Override
    public String toString() {
        return "AgentIdentity[nodeId=" + nodeId + "]";
    }

    public String encode(String message) {
        if (!legacy()) {
            return message;
        }
        JSONObject wrapper = new JSONObject();
        wrapper.put("encrypted", true);
        wrapper.put("data", new AESCrypto(credential).encrypt(message));
        return wrapper.toJSONString();
    }

    public boolean legacy() {
        return !credential.startsWith("mtls:");
    }

    public String decode(String message) {
        if (!legacy()) {
            return message;
        }
        JSONObject wrapper = JSON.parseObject(message);
        if (!Boolean.TRUE.equals(wrapper.get("encrypted")) || !(wrapper.get("data") instanceof String data)) {
            throw new IllegalArgumentException("旧节点必须使用加密报文");
        }
        return new AESCrypto(credential).decryptString(data);
    }
}
