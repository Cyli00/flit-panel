package com.admin.common.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class NodeClock {
    private static final long PERIOD = TimeUnit.SECONDS.toNanos(30);
    private static final long MAX_AGE = TimeUnit.SECONDS.toNanos(75);

    record Sample(long offsetMs, long rttMs) {}

    private String pending;
    private boolean started;
    private long sentAt;
    private long sentTick;
    private long sampledTick;
    private Sample sample;

    synchronized String probe(long now, long tick) {
        if (started && tick - sentTick < PERIOD) return null;
        started = true;
        sentAt = now;
        sentTick = tick;
        pending = UUID.randomUUID().toString();
        return JSON.toJSONString(Map.of("type", "ClockProbe", "requestId", pending));
    }

    private static Long timestamp(Object value) {
        if (!(value instanceof Long || value instanceof Integer)) return null;
        long millis = ((Number) value).longValue();
        return millis >= -62135596800000L && millis <= 253402300799999L ? millis : null;
    }

    synchronized void accept(JSONObject response, long now, long tick) {
        if (pending == null || !pending.equals(response.get("requestId"))) return;
        pending = null;
        if (!Boolean.TRUE.equals(response.get("success")) || !(response.get("data") instanceof JSONObject data)) return;
        Long received = timestamp(data.get("receivedAt"));
        Long sent = timestamp(data.get("sentAt"));
        if (received == null || sent == null || sent < received) return;

        long elapsed = TimeUnit.NANOSECONDS.toMillis(tick - sentTick);
        long rtt = elapsed - (sent - received);
        if (elapsed < 0 || elapsed > 5000 || Math.abs(now - sentAt - elapsed) > 100 || rtt < -1 || rtt > 2000) return;
        sample = new Sample(((received - sentAt) + (sent - now)) / 2, Math.max(0, rtt));
        sampledTick = tick;
    }

    synchronized Sample current(long tick) {
        return sample != null && tick - sampledTick < MAX_AGE ? sample : null;
    }
}
