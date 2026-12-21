package com.admin.service;

import com.admin.agent.AgentPeers;
import com.admin.common.lang.R;
import com.admin.entity.Node;
import com.admin.entity.Tunnel;
import com.admin.mapper.NodeMapper;
import com.admin.mapper.TunnelMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

@Service
@Slf4j
@RequiredArgsConstructor
public class RelayUpgrade {
    private static final ReentrantReadWriteLock topology = new ReentrantReadWriteLock();
    private static final Set<String> EXISTING = Set.of("tls", "wss", "tcp", "mtls", "mwss", "mtcp", "quic");
    private final TunnelMapper tunnels;
    private final NodeMapper nodes;
    private final JdbcTemplate jdbc;

    public static R whileStable(Supplier<R> task) {
        if (!topology.readLock().tryLock()) {
            return R.err("隧道切换中，请稍后重试");
        }
        try {
            return task.get();
        } finally {
            topology.readLock().unlock();
        }
    }

    static void enforceWhenStable(Runnable task) {
        try {
            if (!topology.readLock().tryLock(65, TimeUnit.SECONDS))
                throw new IllegalStateException("等待链路操作超时");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("配额检查中断", interrupted);
        }
        try {
            task.run();
        } finally {
            topology.readLock().unlock();
        }
    }

    public static boolean supported(String protocol) {
        return protocol != null && (EXISTING.contains(protocol) || AgentPeers.PROTOCOL.equals(protocol));
    }

    public static boolean ready(Node node) {
        return node != null && Objects.equals(node.getStatus(), 1) && node.getSecret() != null
                && node.getSecret().startsWith("mtls:");
    }

    public static R exclusive(Supplier<R> task) {
        if (!topology.writeLock().tryLock()) return R.err("正在调整转发，请稍后重试");
        try {
            return task.get();
        } finally {
            topology.writeLock().unlock();
        }
    }

    public R upgrade(Long id, String expected) {
        if (id == null || id <= 0 || expected == null || !EXISTING.contains(expected)) {
            return R.err("无效的隧道或原协议");
        }
        return exclusive(() -> {
            Tunnel tunnel = tunnels.selectById(id);
            if (tunnel == null || !Objects.equals(tunnel.getType(), 2)) {
                return R.err("请选择双节点隧道");
            }
            if (AgentPeers.PROTOCOL.equals(tunnel.getProtocol())) {
                return R.ok();
            }
            if (!expected.equals(tunnel.getProtocol())) {
                return R.err("原协议已变化，请刷新");
            }
            if (Objects.equals(tunnel.getInNodeId(), tunnel.getOutNodeId())
                    || !ready(nodes.selectById(tunnel.getInNodeId())) || !ready(nodes.selectById(tunnel.getOutNodeId()))) {
                return R.err("入口和出口都需要完成安全迁移并在线");
            }
            var names = jdbc.query("""
                    SELECT f.id, f.user_id, IFNULL(g.id,0) FROM `forward` f
                    LEFT JOIN user_tunnel g ON g.user_id=f.user_id AND g.tunnel_id=f.tunnel_id
                    WHERE f.tunnel_id=? ORDER BY f.id LIMIT 4097
                    """, (rs, i) -> rs.getInt(1) + "_" + rs.getInt(2) + "_" + rs.getInt(3), id);
            if (names.size() > 4096) {
                return R.err("当前单次切换支持最多 4096 条转发");
            }
            return switchNodes(tunnel, names);
        });
    }

    private R switchNodes(Tunnel tunnel, List<String> names) {
        String old = tunnel.getProtocol();
        var steps = new ArrayList<RelayDeploy.Step>();
        for (boolean exit : new boolean[]{true, false}) {
            long node = exit ? tunnel.getOutNodeId() : tunnel.getInNodeId();
            for (int i = 0; i < names.size(); i += 64) {
                var batch = names.subList(i, Math.min(i + 64, names.size()));
                steps.add(new RelayDeploy.Step(node, "SwitchRelay",
                        Map.of("from", old, "to", AgentPeers.PROTOCOL, "names", batch, "exit", exit),
                        "SwitchRelay", Map.of("from", AgentPeers.PROTOCOL, "to", old, "names", batch, "exit", exit)));
            }
        }
        return RelayDeploy.execute(steps, () -> commitUpgrade(tunnel, old), 15, 12);
    }

    private R commitUpgrade(Tunnel tunnel, String old) {
        try {
            if (jdbc.update("UPDATE tunnel SET protocol=?,updated_time=? WHERE id=? AND protocol=? AND in_node_id=? AND out_node_id=?",
                    AgentPeers.PROTOCOL, System.currentTimeMillis(), tunnel.getId(), old, tunnel.getInNodeId(), tunnel.getOutNodeId()) == 1) {
                return R.ok();
            }
        } catch (RuntimeException e) {
            log.warn("隧道 {} 切换未确认，错误类型 {}", tunnel.getId(), e.getClass().getSimpleName());
            try {
                Tunnel current = tunnels.selectById(tunnel.getId());
                if (current != null && AgentPeers.PROTOCOL.equals(current.getProtocol())) {
                    return R.ok();
                }
                if (current == null || !old.equals(current.getProtocol())) {
                    throw new RelayDeploy.UncertainCommit("隧道已变化，请重新核对隧道状态");
                }
            } catch (RelayDeploy.UncertainCommit changed) {
                throw changed;
            } catch (RuntimeException lookupFailed) {
                log.error("无法确认隧道 {} 协议写入结果", tunnel.getId());
                throw new RelayDeploy.UncertainCommit("数据库写入结果未知，请恢复数据库后重新核对隧道状态");
            }
        }
        return R.err("切换失败，隧道协议未更新");
    }
}
