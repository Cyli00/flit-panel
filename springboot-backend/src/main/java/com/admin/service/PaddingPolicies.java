package com.admin.service;

import com.admin.common.exception.RequestRejectedException;
import com.admin.common.utils.WebSocketServer;
import com.alibaba.fastjson2.JSON;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
@Slf4j
@RequiredArgsConstructor
public class PaddingPolicies {
    private final JdbcTemplate jdbc;
    private final AtomicBoolean sending = new AtomicBoolean();
    private long cursorForward;
    private long cursorNode;
    private static final String TARGETS = """
            FROM forward_port p JOIN `forward` f ON f.id=p.forward_id
            JOIN chain_tunnel c ON c.tunnel_id=f.tunnel_id AND c.node_id=p.node_id
            JOIN padding_scheme_config s ON s.id=c.padding_config_id
            JOIN node n ON n.id=p.node_id
            LEFT JOIN user_tunnel g ON g.user_id=f.user_id AND g.tunnel_id=f.tunnel_id
            WHERE IFNULL(p.padding_md5,'')<>s.active_md5
            """;

    public record Input(Long id, Long revision, String name, String mode, Integer poolSize, Integer minutes, String text) {}
    public record Revision(long id, long revision) {}
    public record View(long id, String name, String mode, int minutes, int poolSize, long revision, String text,
                       String md5, boolean warning, int pending) {}
    private record Target(long node, long forward, String service, String scheme, String md5) {}

    public List<View> list() {
        Map<Long,Integer> waiting = new HashMap<>();
        jdbc.query("SELECT s.id, COUNT(*) " + TARGETS + " GROUP BY s.id", rs -> {
            waiting.put(rs.getLong(1), rs.getInt(2));
        });
        return jdbc.query("SELECT *, JSON_LENGTH(pool_json) AS pool_size FROM padding_scheme_config ORDER BY id",
                (rs, i) -> new View(rs.getLong("id"), rs.getString("name"), rs.getString("mode"),
                        rs.getInt("rotate_interval_min"), rs.getInt("pool_size"), rs.getLong("updated_time"),
                        rs.getString("active_scheme"), rs.getString("active_md5"),
                        PaddingScheme.parse(rs.getString("active_scheme")).warning(), waiting.getOrDefault(rs.getLong("id"),0)));
    }

    public PaddingScheme current(long id) {
        var result = jdbc.queryForList("SELECT active_scheme FROM padding_scheme_config WHERE id=?", String.class, id);
        if (result.isEmpty()) throw new RequestRejectedException("Padding 策略不存在");
        return PaddingScheme.parse(result.getFirst());
    }

    @Transactional
    public void save(Input input) {
        if (input.name == null || input.name.isBlank() || input.name.length() > 100 || input.mode == null ||
                !Set.of("random","pool","custom").contains(input.mode) || input.minutes == null || input.minutes < 0 || input.minutes > 525600 ||
                ("custom".equals(input.mode) && input.minutes != 0))
            throw new RequestRejectedException("请检查策略名称、模式和轮换间隔，自定义策略需手动更新");
        var pool = new ArrayList<String>();
        if ("pool".equals(input.mode)) {
            if (input.poolSize == null || input.poolSize < 2 || input.poolSize > 20) throw new RequestRejectedException("策略池大小应为 2 至 20");
            for (int i = 0; i < input.poolSize; i++) pool.add(PaddingScheme.generate().text());
        }
        var scheme = switch (input.mode) {
            case "pool" -> PaddingScheme.parse(pool.getFirst());
            case "custom" -> PaddingScheme.parse(input.text);
            default -> PaddingScheme.generate();
        };
        long now = System.currentTimeMillis();
        if (input.id == null) {
            if (jdbc.queryForObject("SELECT COUNT(*) FROM padding_scheme_config", Integer.class) >= 128)
                throw new RequestRejectedException("最多配置 128 个策略");
            jdbc.update("""
                    INSERT INTO padding_scheme_config(name,mode,rotate_interval_min,active_scheme,active_md5,pool_json,pool_index,updated_time)
                    VALUES(?,?,?,?,?,?,0,?)
                    """, input.name.trim(), input.mode, input.minutes, scheme.text(), scheme.md5(), JSON.toJSONString(pool), now);
        } else {
            check(jdbc.update("""
                    UPDATE padding_scheme_config SET name=?,mode=?,rotate_interval_min=?,active_scheme=?,active_md5=?,
                    pool_json=?,pool_index=0,updated_time=GREATEST(updated_time+1,?) WHERE id=? AND updated_time=?
                    """, input.name.trim(), input.mode, input.minutes, scheme.text(), scheme.md5(), JSON.toJSONString(pool),
                    now, input.id, input.revision));
        }
    }

    private void check(int changed) {
        if (changed != 1) throw new RequestRejectedException("策略已变更、正在使用或不存在，请刷新重试");
    }

    public void delete(Revision revision) {
        check(jdbc.update("""
                DELETE FROM padding_scheme_config WHERE id=? AND updated_time=?
                AND NOT EXISTS(SELECT 1 FROM chain_tunnel WHERE padding_config_id=?)
                """, revision.id, revision.revision, revision.id));
    }

    public void rotate(Revision revision) {
        var configs = jdbc.queryForList("SELECT mode,pool_json,pool_index FROM padding_scheme_config WHERE id=? AND updated_time=?",
                revision.id, revision.revision);
        check(configs.size());
        var config = configs.getFirst();
        int index = 0;
        PaddingScheme next;
        if ("pool".equals(config.get("mode"))) {
            var pool = JSON.parseArray((String)config.get("pool_json"), String.class);
            index = (((Number) config.get("pool_index")).intValue() + 1) % pool.size();
            next = PaddingScheme.parse(pool.get(index));
        } else if ("random".equals(config.get("mode"))) {
            next = PaddingScheme.generate();
        } else throw new RequestRejectedException("自定义策略请编辑后保存");
        check(jdbc.update("""
                UPDATE padding_scheme_config SET pool_index=?,active_scheme=?,active_md5=?,updated_time=GREATEST(updated_time+1,?)
                WHERE id=? AND updated_time=?
                """, index, next.text(), next.md5(), System.currentTimeMillis(), revision.id, revision.revision));
    }

    @Scheduled(fixedDelay = 15000)
    public void scheduled() {
        var due = jdbc.query("""
                SELECT id,updated_time FROM padding_scheme_config WHERE rotate_interval_min>0
                AND updated_time+CAST(rotate_interval_min AS SIGNED)*60000<=? ORDER BY updated_time LIMIT 128
                """, (rs, i) -> new Revision(rs.getLong(1),rs.getLong(2)), System.currentTimeMillis());
        for (var revision : due) {
            try {
                rotate(revision);
            } catch (RuntimeException e) {
                log.warn("策略 {} 自动轮换失败", revision.id, e);
            }
        }
    }

    @Async
    public void reconnect(long node) {
        jdbc.update("UPDATE forward_port SET padding_md5=NULL WHERE node_id=? AND padding_md5 IS NOT NULL", node);
        dispatch();
    }

    @Async
    @Scheduled(fixedDelay = 5000)
    public void dispatch() {
        if (!sending.compareAndSet(false, true)) return;
        try {
            var targets = jdbc.query("""
                    SELECT p.node_id,f.id,CONCAT(f.id,'_',f.user_id,'_',IFNULL(g.id,0),'_tls'),s.active_scheme,s.active_md5
                    """ + TARGETS + " AND n.status=1 ORDER BY (p.forward_id,p.node_id)<=(?,?),p.forward_id,p.node_id LIMIT 32",
                    (rs,i) -> new Target(rs.getLong(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getString(5)),
                    cursorForward, cursorNode);
            long deadline = System.nanoTime() + 15_000_000_000L;
            for (Target t : targets) {
                if (Thread.currentThread().isInterrupted() || System.nanoTime() > deadline) return;
                cursorForward = t.forward;
                cursorNode = t.node;
                if (!WebSocketServer.supportsPadding(t.node)) continue;
                var reply = WebSocketServer.send_msg(t.node, Map.of("service",t.service,"scheme",t.scheme,"md5",t.md5),
                        "UpdatePaddingScheme");
                if ("OK".equals(reply.getMsg()))
                    jdbc.update("UPDATE forward_port SET padding_md5=? WHERE node_id=? AND forward_id=?",t.md5,t.node,t.forward);
                else log.warn("节点 {} 的转发 {} 尚未确认策略更新", t.node, t.forward);
            }
        } finally {
            sending.set(false);
        }
    }
}
