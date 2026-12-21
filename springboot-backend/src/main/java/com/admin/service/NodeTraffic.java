package com.admin.service;

import com.admin.agent.AgentIdentity;
import com.admin.entity.Node;
import com.admin.entity.Node.MonthlyTraffic;
import com.alibaba.fastjson2.JSONObject;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class NodeTraffic {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;

    private record Reading(long sent, long received, long uptime) {
        static Reading parse(JSONObject data) {
            Long sent = counter(data.get("bytes_transmitted"));
            Long received = counter(data.get("bytes_received"));
            Long uptime = counter(data.get("uptime"));
            if (sent == null || received == null || uptime == null || uptime == 0 || sent == 0 && received == 0)
                return null;
            return new Reading(sent, received, uptime);
        }

        private static Long counter(Object value) {
            if (!(value instanceof Integer || value instanceof Long)) return null;
            long n = ((Number) value).longValue();
            return n >= 0 ? n : null;
        }
    }

    static long nextReset(long now, int day) {
        LocalDate today = Instant.ofEpochMilli(now).atZone(ZONE).toLocalDate();
        LocalDate next = today.withDayOfMonth(Math.min(day, today.lengthOfMonth()));
        if (!next.isAfter(today)) {
            LocalDate month = today.withDayOfMonth(1).plusMonths(1);
            next = month.withDayOfMonth(Math.min(day, month.lengthOfMonth()));
        }
        return next.atStartOfDay(ZONE).toInstant().toEpochMilli();
    }

    private static MonthlyTraffic empty(int day, long now) {
        return new MonthlyTraffic(day, nextReset(now, day), 0, 0);
    }

    public void attach(List<Node> nodes) {
        if (nodes.isEmpty()) return;
        long now = System.currentTimeMillis();
        Map<Long, MonthlyTraffic> totals = new HashMap<>();
        jdbc.query("SELECT node_id,reset_day,next_reset,uploaded,downloaded FROM node_traffic", rs -> {
            int day = rs.getInt(2);
            long next = rs.getLong(3);
            totals.put(rs.getLong(1), next <= now ? empty(day, now) :
                    new MonthlyTraffic(day, next, rs.getLong(4), rs.getLong(5)));
        });
        MonthlyTraffic initial = empty(1, now);
        nodes.forEach(node -> node.setMonthlyTraffic(totals.getOrDefault(node.getId(), initial)));
    }

    public void configure(long id, Integer day) {
        if (day == null) return;
        long now = System.currentTimeMillis();
        long next = nextReset(now, day);
        jdbc.update("""
                INSERT INTO node_traffic (node_id,reset_day,next_reset) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE uploaded=IF(next_reset<=?,0,uploaded),
                    downloaded=IF(next_reset<=?,0,downloaded),sampled_at=IF(next_reset<=?,NULL,sampled_at),
                    reset_day=?,next_reset=?
                """, id, day, next, now, now, now, day, next);
    }

    @Transactional
    public MonthlyTraffic record(AgentIdentity agent, JSONObject data, long observed) {
        Reading sample = Reading.parse(data);
        if (sample == null) return null;
        var rows = jdbc.query("""
                SELECT t.reset_day,t.next_reset,t.uploaded,t.downloaded,t.last_sent,t.last_received,
                       t.last_uptime,t.sampled_at
                FROM node n LEFT JOIN node_traffic t ON t.node_id=n.id
                WHERE n.id=? AND BINARY n.secret=? FOR UPDATE
                """, (rs, i) -> {
            int day = rs.getInt("reset_day");
            if (day == 0) day = 1;
            long next = rs.getLong("next_reset");
            long last = rs.getLong("sampled_at");
            if (next <= observed || last == 0) return empty(day, observed);
            if (last >= observed) return null;
            boolean reboot = sample.uptime < rs.getLong("last_uptime")
                    || sample.uptime + 2 < (observed - last) / 1000;
            long sent = reboot ? sample.sent : Math.max(0, sample.sent - rs.getLong("last_sent"));
            long received = reboot ? sample.received : Math.max(0, sample.received - rs.getLong("last_received"));
            return new MonthlyTraffic(day, next, Math.addExact(rs.getLong("uploaded"), sent),
                    Math.addExact(rs.getLong("downloaded"), received));
        }, agent.nodeId(), agent.credential());
        if (rows.isEmpty() || rows.getFirst() == null) return null;
        var totals = rows.getFirst();
        jdbc.update("""
                INSERT INTO node_traffic(node_id,reset_day,next_reset,uploaded,downloaded,last_sent,last_received,last_uptime,sampled_at)
                VALUES(?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE next_reset=?,uploaded=?,downloaded=?,last_sent=?,last_received=?,last_uptime=?,sampled_at=?
                """, agent.nodeId(), totals.resetDay(), totals.nextReset(), totals.uploaded(), totals.downloaded(),
                sample.sent, sample.received, sample.uptime, observed, totals.nextReset(), totals.uploaded(),
                totals.downloaded(), sample.sent, sample.received, sample.uptime, observed);
        return totals;
    }
}
