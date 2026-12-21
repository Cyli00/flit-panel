package com.admin.common.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class NodeClockTest {
    private static final long NOW = 1_800_000_000_000L;
    private final NodeClock clock = new NodeClock();

    private JSONObject reply(long at, long received, long sent) {
        var probe = JSON.parseObject(clock.probe(NOW + at, TimeUnit.MILLISECONDS.toNanos(at)));
        return JSONObject.of("requestId", probe.getString("requestId"), "success", true,
                "data", JSONObject.of("receivedAt", NOW + at + received, "sentAt", NOW + at + sent));
    }

    @Test
    void reportsSignedOffsetExcludingTimeInAgentQueue() {
        assertNull(clock.current(0));
        clock.accept(reply(0, 5030, 5210), NOW + 240, 240_000_000L);
        assertEquals(new NodeClock.Sample(5000, 60), clock.current(250_000_000L));
        assertNull(clock.probe(NOW + 29999, 29_999_000_000L));
        clock.accept(reply(30000, -59960, -59950), NOW + 30090, 30_090_000_000L);
        assertEquals(new NodeClock.Sample(-60000, 80), clock.current(31_000_000_000L));
        assertNull(clock.current(106_000_000_000L));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs = {-2208988800000L, -1, 0, 1, 2147483647L})
    void reportsResetClockFromWire(long millis) {
        var wire = JSON.toJSONString(reply(0, millis - NOW, millis - NOW));
        clock.accept(JSON.parseObject(wire), NOW + 20, 20_000_000L);
        assertEquals(new NodeClock.Sample(millis - NOW - 10, 20), clock.current(20_000_000L));
    }

    @Test
    void ignoresUnsolicitedRepeatedAndSupersededResponses() {
        var expired = reply(0, 10, 10);
        var next = reply(30000, 10, 10);
        clock.accept(expired, NOW + 30020, 30_020_000_000L);
        assertNull(clock.current(30_020_000_000L));
        clock.accept(next, NOW + 30020, 30_020_000_000L);
        clock.accept(next, NOW + 30100, 30_100_000_000L);
        assertEquals(new NodeClock.Sample(0, 20), clock.current(30_110_000_000L));
    }

    @Test
    void rejectsHighLatencyClockStepsAndMalformedValues() {
        clock.accept(reply(0, 1500, 1500), NOW + 3000, 3_000_000_000L);
        assertNull(clock.current(3_000_000_000L));
        assertNull(clock.probe(NOW + 4000, 4_000_000_000L));
        clock.accept(reply(30000, 10, 10), NOW + 32000, 30_020_000_000L);
        assertNull(clock.current(30_020_000_000L));
        clock.accept(reply(60000, 10, -10), NOW + 60020, 60_020_000_000L);
        assertNull(clock.current(60_020_000_000L));
        var malformed = reply(90000, 0, 10);
        malformed.getJSONObject("data").put("receivedAt", "bad");
        clock.accept(malformed, NOW + 90020, 90_020_000_000L);
        assertNull(clock.current(90_020_000_000L));
    }
}
