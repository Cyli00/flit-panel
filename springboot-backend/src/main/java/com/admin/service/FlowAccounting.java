package com.admin.service;

import com.admin.agent.AgentIdentity;
import com.admin.common.dto.FlowDto;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class FlowAccounting {
    private final JdbcTemplate jdbc;

    private record Rule(long user, Integer grant, BigDecimal ratio, int multiplier, long primaryEntry) {
        long bill(long bytes) {
            if (ratio.signum() < 0 || (multiplier != 1 && multiplier != 2)) {
                throw new ArithmeticException("流量倍率无效");
            }
            long scaled = ratio.multiply(BigDecimal.valueOf(bytes)).setScale(0, RoundingMode.DOWN).longValueExact();
            return Math.multiplyExact(scaled, multiplier);
        }

        Result accepted() {
            return new Result(200, "ok", user, grant);
        }
    }

    private record Receipt(String batch, long input, long output) {}

    public record Result(int status, String body, long user, Integer grant) {
        private Result(int status, String body) {
            this(status, body, 0, null);
        }
    }

    @Transactional(timeout = 8)
    public Result record(AgentIdentity identity, FlowDto report) {
        String[] parts = report.getN().split("_");
        long forward = Long.parseLong(parts[0]);
        long user = Long.parseLong(parts[1]);
        long grant = Long.parseLong(parts[2]);
        var matches = jdbc.query("""
                SELECT f.user_id, g.id AS grant_id, t.traffic_ratio, t.flow, t.in_node_id
                FROM `forward` f
                JOIN tunnel t ON t.id=f.tunnel_id
                JOIN node n ON n.id=t.in_node_id OR (t.protocol='flit-path' AND EXISTS (
                    SELECT 1 FROM chain_tunnel c WHERE c.tunnel_id=t.id AND c.node_id=n.id AND c.inx=0))
                JOIN `user` u ON u.id=f.user_id
                LEFT JOIN user_tunnel g ON g.user_id=f.user_id AND g.tunnel_id=f.tunnel_id
                WHERE f.id=? AND f.user_id=? AND n.id=? AND BINARY n.secret=?
                  AND (g.id=? OR (g.id IS NULL AND ?=0 AND u.role_id=0))
                LIMIT 1 FOR UPDATE
                """, (rs, row) -> new Rule(rs.getLong(1), rs.getObject(2, Integer.class),
                rs.getBigDecimal(3), rs.getInt(4), rs.getLong(5)), forward, user, identity.nodeId(), identity.credential(), grant, grant);
        if (matches.isEmpty() || !Instant.now().isBefore(identity.expires())) {
            return new Result(403, null);
        }

        Rule rule = matches.get(0);
        if (report.getBatch() != null) {
            String transport = rule.primaryEntry() == identity.nodeId() ? parts[3] : parts[3] + ":" + identity.nodeId();
            var receipts = jdbc.query("""
                    SELECT batch, input_bytes, output_bytes FROM flow_receipt
                    WHERE forward_id=? AND transport=? FOR UPDATE
                    """, (rs, row) -> new Receipt(rs.getString(1), rs.getLong(2), rs.getLong(3)), forward, transport);
            Receipt previous = receipts.isEmpty() ? null : receipts.get(0);
            if (previous != null && previous.batch().equals(report.getBatch())) {
                return previous.input() == report.getD() && previous.output() == report.getU()
                        ? rule.accepted() : new Result(409, null);
            }
            String cursor = previous == null ? null : previous.batch();
            if (!Objects.equals(cursor, report.getAfter())) {
                return report.getAfter() == null ? new Result(200, "sync:" + cursor) : new Result(409, null);
            }
            if (previous == null) {
                jdbc.update("INSERT INTO flow_receipt (forward_id,transport,batch,input_bytes,output_bytes) VALUES (?,?,?,?,?)",
                        forward, transport, report.getBatch(), report.getD(), report.getU());
            } else {
                jdbc.update("UPDATE flow_receipt SET batch=?,input_bytes=?,output_bytes=? WHERE forward_id=? AND transport=?",
                        report.getBatch(), report.getD(), report.getU(), forward, transport);
            }
        }

        long input = rule.bill(report.getD());
        long output = rule.bill(report.getU());
        jdbc.update("UPDATE `forward` SET in_flow=in_flow+?,out_flow=out_flow+? WHERE id=?", input, output, forward);
        jdbc.update("UPDATE `user` SET in_flow=in_flow+?,out_flow=out_flow+? WHERE id=?", input, output, user);
        if (rule.grant() != null) {
            jdbc.update("UPDATE user_tunnel SET in_flow=in_flow+?,out_flow=out_flow+? WHERE id=?", input, output, grant);
        }
        return rule.accepted();
    }
}
