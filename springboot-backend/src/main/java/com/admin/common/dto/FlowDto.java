package com.admin.common.dto;

import com.alibaba.fastjson2.JSON;
import lombok.Value;

@Value
public class FlowDto {
    String n;
    long u;
    long d;
    String batch;
    String after;

    private static long bytes(Object value) {
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < 0) {
            throw new IllegalArgumentException("无效的流量数值");
        }
        return ((Number) value).longValue();
    }

    private static String receipt(Object value) {
        if (value == null || value instanceof String s && s.matches("[a-f0-9]{32}")) {
            return (String) value;
        }
        throw new IllegalArgumentException("无效的批次");
    }

    public static FlowDto decode(String body, boolean legacy) {
        var data = JSON.parseObject(body);
        String batch = receipt(data.get("batch"));
        String after = receipt(data.get("after"));
        String name = (String) data.get("n");
        if (name == null || (batch == null && (!legacy || after != null))
                || (!name.equals("web_api") && !name.matches("[1-9][0-9]{0,9}_[1-9][0-9]{0,9}_(0|[1-9][0-9]{0,9})"
                + (batch == null ? "(_(tcp|udp))?" : "_(tcp|udp)")))) {
            throw new IllegalArgumentException("无效的上报格式");
        }
        return new FlowDto(name, bytes(data.get("u")), bytes(data.get("d")), batch, after);
    }
}
