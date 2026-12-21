package com.admin.service;

import com.admin.agent.AgentPeers;
import com.admin.common.dto.ForwardWithTunnelDto;
import com.admin.common.exception.RequestRejectedException;
import com.admin.common.utils.WebSocketServer;
import com.admin.entity.Forward;
import com.admin.entity.Node;
import com.admin.entity.Tunnel;
import com.admin.mapper.NodeMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
@RequiredArgsConstructor
public class RelayPaths {
    public static final String PATH = "flit-path";
    private static final Set<String> TRANSPORTS = Set.of("ptls", "tls", "wss", "tcp", "mwss", "mtcp");
    private final JdbcTemplate jdbc;
    private final NodeMapper nodes;
    private final PaddingPolicies policies;

    public static boolean selectable(String protocol) {
        return protocol != null && TRANSPORTS.contains(protocol);
    }

    public record Hop(List<Long> nodes, String strategy, String protocol, Long paddingConfigId, Boolean reuse) {
        public Hop {
            reuse = Boolean.TRUE.equals(reuse);
        }

        public String transport() {
            return reuse ? AgentPeers.POOL : protocol;
        }
    }
    public record Port(long nodeId, String ip, int port, int hop, String nodeName) {}

    public static boolean managed(Tunnel t) {
        return t != null && PATH.equals(t.getProtocol());
    }

    public static BitSet allowed(Node node) {
        BitSet ports = new BitSet(65536);
        String range = node.getPortRange();
        if (range == null || range.isBlank()) {
            ports.set(node.getPortSta(), node.getPortEnd() + 1);
            return ports;
        }
        if (range.length() > 1024) throw new RequestRejectedException("端口列表过长");
        for (String part : range.split(",", -1)) {
            if (!part.matches("[1-9][0-9]{0,4}(-[1-9][0-9]{0,4})?"))
                throw new RequestRejectedException("端口列表格式应为 1000-2000,8443");
            String[] bounds = part.split("-");
            int min = Integer.parseInt(bounds[0]);
            int max = Integer.parseInt(bounds[bounds.length - 1]);
            if (min > max || max > 65535 || !ports.get(min, max + 1).isEmpty())
                throw new RequestRejectedException("端口范围重复或越界");
            ports.set(min, max + 1);
        }
        return ports;
    }

    public static void normalize(Node node) {
        BitSet ports = allowed(node);
        node.setPortSta(ports.nextSetBit(1));
        node.setPortEnd(ports.length() - 1);
        if (node.getPortRange() == null || node.getPortRange().isBlank())
            node.setPortRange(node.getPortSta() + "-" + node.getPortEnd());
    }

    public Set<Long> referencedNodes() {
        return new HashSet<>(jdbc.queryForList("""
                SELECT node_id FROM chain_tunnel
                UNION SELECT in_node_id FROM tunnel
                UNION SELECT out_node_id FROM tunnel
                """, Long.class));
    }

    public void checkCleanupNodes(long userId, Integer tunnelId) {
        jdbc.query("""
                SELECT DISTINCT p.node_id FROM forward_port p JOIN `forward` f ON p.forward_id=f.id
                WHERE f.user_id=? AND (? IS NULL OR f.tunnel_id=?)
                """, rs -> {
            long id = rs.getLong(1);
            if (!WebSocketServer.connected(id))
                throw new RequestRejectedException("节点 " + id + " 离线，尚未删除任何转发，请在重连后重试");
        }, userId, tunnelId, tunnelId);
    }

    public void validate(List<Hop> hops, Tunnel tunnel) {
        if (tunnel.getType() != 2 || hops == null || hops.size() < 2 || hops.size() > 10)
            throw new RequestRejectedException("链路需要入口、出口和最多 8 组中转");
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < hops.size(); i++) {
            Hop hop = hops.get(i);
            if (hop == null || hop.nodes == null || hop.nodes.isEmpty() || hop.nodes.size() > 8 ||
                    hop.strategy == null || !Set.of("fifo", "round", "rand").contains(hop.strategy))
                throw new RequestRejectedException("每跳请选择 1 至 8 个节点和有效策略");
            if (hop.nodes.stream().anyMatch(Objects::isNull)) throw new RequestRejectedException("节点 ID 不能为空");
            if (i == 0 && hop.protocol != null)
                throw new RequestRejectedException("首个入口不接受节点间协议");
            if (i > 0 && !selectable(hop.protocol) && !(managed(tunnel) && AgentPeers.PROTOCOL.equals(hop.protocol)))
                throw new RequestRejectedException("请选择有效的下游协议");
            if ("ptls".equals(hop.protocol)) {
                if (hop.paddingConfigId == null) throw new RequestRejectedException("请选择 PTLS 的 Padding 策略");
                policies.current(hop.paddingConfigId);
                if (!java.util.stream.Stream.concat(hop.nodes.stream(), hops.get(i-1).nodes.stream())
                        .allMatch(id -> WebSocketServer.supportsPadding(id, hop.reuse)))
                    throw new RequestRejectedException(hop.reuse ? "启用 PTLS 连接复用需要相邻两跳的全部节点升级并在线" : "使用 ptls 的相邻两跳都需升级 Agent 并在线");
            } else if (hop.reuse || hop.paddingConfigId != null) {
                throw new RequestRejectedException("仅 PTLS 支持 Padding 策略和连接复用");
            }
            for (Long id : hop.nodes) {
                if (id < 1 || !seen.add(id) || seen.size() > 24)
                    throw new RequestRejectedException("节点不能重复，整条路径最多 24 个节点");
                if (!RelayUpgrade.ready(nodes.selectById(id)))
                    throw new RequestRejectedException("链上节点必须已安全接入并在线");
            }
        }
        if (!managed(tunnel) && !hops.getLast().protocol.equals(tunnel.getProtocol()))
            throw new RequestRejectedException("出口协议与链路配置不匹配");
        if (!hops.getFirst().nodes.getFirst().equals(tunnel.getInNodeId()) ||
                !hops.getLast().nodes.getFirst().equals(tunnel.getOutNodeId()))
            throw new RequestRejectedException("主入口或主出口与链路不匹配");
    }

    public static List<Hop> endpoints(Tunnel tunnel, Long paddingConfigId, Boolean reuse) {
        var entry = new Hop(List.of(tunnel.getInNodeId()), "fifo", null, null, false);
        return tunnel.getType() == 1 ? List.of(entry)
                : List.of(entry, new Hop(List.of(tunnel.getOutNodeId()), "fifo", tunnel.getProtocol(), paddingConfigId, reuse));
    }

    public List<Hop> route(Tunnel tunnel) {
        return managed(tunnel) ? load(tunnel.getId()) : endpoints(tunnel, null, false);
    }

    public void save(Tunnel tunnel) {
        var hops = managed(tunnel) ? tunnel.getHops() : route(tunnel);
        jdbc.update("DELETE FROM chain_tunnel WHERE tunnel_id=?", tunnel.getId());
        for (int i = 0; i < hops.size(); i++) {
            Hop hop = hops.get(i);
            int role = i == 0 ? 1 : i == hops.size() - 1 ? 3 : 2;
            String protocol = i == 0 ? "tcp" : hop.transport();
            for (int p = 0; p < hop.nodes.size(); p++)
                jdbc.update("INSERT INTO chain_tunnel(tunnel_id,inx,position_in_group,chain_type,node_id,strategy,protocol,padding_config_id) VALUES(?,?,?,?,?,?,?,?)",
                        tunnel.getId(), i, p, role, hop.nodes.get(p), hop.strategy, protocol, hop.paddingConfigId);
        }
    }

    public List<Hop> load(long id) {
        var groups = new ArrayList<Hop>();
        jdbc.query("SELECT * FROM chain_tunnel WHERE tunnel_id=? ORDER BY inx,position_in_group", rs -> {
            int index = rs.getInt("inx");
            if (index == groups.size()) {
                String protocol = rs.getString("protocol");
                boolean reuse = AgentPeers.POOL.equals(protocol);
                groups.add(new Hop(new ArrayList<>(), rs.getString("strategy"), index == 0 ? null : reuse ? "ptls" : protocol,
                        rs.getObject("padding_config_id", Long.class), reuse));
            }
            groups.get(index).nodes.add(rs.getLong("node_id"));
        }, id);
        if (groups.size() < 2) throw new RequestRejectedException("链路配置不完整");
        return groups;
    }

    public List<TcpProbe> diagnose(Tunnel t, long forward, boolean admin) {
        var hops = load(t.getId());
        var assigned = ports(forward);
        var results = new ArrayList<TcpProbe>();
        long deadline = System.nanoTime() + 12_000_000_000L;
        Node source = nodes.selectById(hops.getFirst().nodes().getFirst());
        for (int i = 1; i < hops.size(); i++) {
            Node target = nodes.selectById(hops.get(i).nodes().getFirst());
            if (source == null || target == null || !assigned.containsKey(target.getId()))
                throw new RequestRejectedException("节点或转发端口已变更，请刷新");
            if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted())
                throw new RequestRejectedException("链路诊断超时，请检查节点状态");
            var probe = TcpProbe.Mode.HOP.ping(source, target.getServerIp(), assigned.get(target.getId()),
                    "首选路径 · 第 " + i + " 跳 TCP");
            results.add(admin ? probe : probe.hidden(i));
            source = target;
        }
        return results;
    }

    public List<Long> entries(Tunnel t) {
        return managed(t) ? load(t.getId()).getFirst().nodes : List.of(t.getInNodeId());
    }

    private record Binding(long node, int port) {}
    private final Map<Long,Set<Integer>> reserved = new HashMap<>();

    public final class Reservation implements AutoCloseable {
        private final List<Binding> bindings = new ArrayList<>();
        private Integer exit;
        private boolean released;

        private final boolean replacing;

        private Reservation(boolean replacing) { this.replacing = replacing; }

        public int entry() { return bindings.getFirst().port; }
        public Integer exit() { return exit; }

        @Override
        public void close() {
            synchronized (reserved) {
                if (released) return;
                released = true;
                for (var binding : bindings) {
                    var held = reserved.get(binding.node);
                    held.remove(binding.port);
                    if (held.isEmpty()) reserved.remove(binding.node);
                }
            }
        }
    }

    private BitSet available(long nodeId, long exclude) {
        Node node = nodes.selectById(nodeId);
        if (node == null) throw new RequestRejectedException("节点不存在");
        var ports = allowed(node);
        reserved.getOrDefault(nodeId, Set.of()).forEach(ports::clear);
        jdbc.query("""
                SELECT port FROM forward_port WHERE node_id=? AND forward_id<>?
                UNION ALL SELECT f.in_port FROM `forward` f JOIN tunnel t ON t.id=f.tunnel_id
                    WHERE t.in_node_id=? AND f.id<>?
                UNION ALL SELECT f.out_port FROM `forward` f JOIN tunnel t ON t.id=f.tunnel_id
                    WHERE t.out_node_id=? AND f.id<>? AND f.out_port IS NOT NULL
                """, rs -> { ports.clear(rs.getInt(1)); }, nodeId, exclude, nodeId, exclude, nodeId, exclude);
        return ports;
    }

    public Reservation reserve(Tunnel tunnel, Integer requested, Forward previous) {
        if (previous != null && previous.getTunnelId().longValue() == tunnel.getId()
                && (requested == null || requested.equals(previous.getInPort()))) return null;
        long exclude = previous == null ? 0 : previous.getId();
        var hops = route(tunnel);
        var allocation = new Reservation(previous != null);
        var free = new HashMap<Long,BitSet>();
        synchronized (reserved) {
            for (var hop : hops) for (long node : hop.nodes()) {
                boolean primary = allocation.bindings.isEmpty();
                if (managed(tunnel) && previous != null && !primary) {
                    allocation.exit = previous.getOutPort();
                    continue;
                }
                var ports = free.computeIfAbsent(node, id -> available(id, exclude));
                int port = primary && requested != null ? requested : ports.nextSetBit(1);
                if (port <= 0 || !ports.get(port)) throw new RequestRejectedException(primary && requested != null
                        ? "指定的入口端口 " + requested + " 已被占用或不在允许范围内" : "节点 " + node + " 端口已用完");
                ports.clear(port);
                allocation.bindings.add(new Binding(node, port));
                if (hop != hops.getFirst() && hop == hops.getLast() && node == hop.nodes().getFirst()) allocation.exit = port;
            }
            for (var binding : allocation.bindings)
                reserved.computeIfAbsent(binding.node, id -> new HashSet<>()).add(binding.port);
        }
        return allocation;
    }

    public Map<Long,Integer> ports(long id) {
        Map<Long,Integer> result = new LinkedHashMap<>();
        jdbc.query("SELECT node_id,port FROM forward_port WHERE forward_id=?", rs -> {
            result.put(rs.getLong(1), rs.getInt(2));
        }, id);
        return result;
    }

    public void updateEntry(Forward before, Forward after, Tunnel tunnel) {
        if (Objects.equals(before.getInPort(), after.getInPort())) return;
        if (jdbc.update("UPDATE forward_port SET port=? WHERE forward_id=? AND node_id=? AND port=?",
                after.getInPort(), before.getId(), tunnel.getInNodeId(), before.getInPort()) != 1)
            throw new RequestRejectedException("入口端口已变化，请刷新重试");
    }

    @Transactional
    public void bind(Forward forward, Reservation allocation) {
        if (allocation == null) return;
        if (allocation.replacing) jdbc.update("DELETE FROM forward_port WHERE forward_id=?", forward.getId());
        for (var binding : allocation.bindings)
            jdbc.update("INSERT INTO forward_port(forward_id,node_id,port) VALUES (?,?,?)",
                    forward.getId(), binding.node, binding.port);
    }

    public void attach(List<ForwardWithTunnelDto> forwards, boolean admin) {
        if (forwards.isEmpty()) return;
        Map<Long,ForwardWithTunnelDto> visible = new HashMap<>();
        forwards.forEach(f -> { f.setPorts(new ArrayList<>()); visible.put(f.getId(), f); });
        var keys = new ArrayList<>(visible.keySet());
        for (int start = 0; start < keys.size(); start += 500) {
            var batch = keys.subList(start, Math.min(start + 500, keys.size()));
            String ids = String.join(",", Collections.nCopies(batch.size(), "?"));
            jdbc.query("""
                    SELECT p.forward_id, p.node_id, IF(c.inx=0,n.ip,n.server_ip), p.port, c.inx, n.name FROM forward_port p
                    JOIN `forward` f ON f.id=p.forward_id JOIN tunnel t ON f.tunnel_id=t.id
                    JOIN chain_tunnel c ON c.tunnel_id=t.id AND c.node_id=p.node_id
                    JOIN node n ON n.id=p.node_id WHERE t.protocol='flit-path' AND p.forward_id IN (""" + ids +
                    ") AND (c.inx=0 OR ?) ORDER BY c.inx,c.position_in_group", rs -> {
                visible.get(rs.getLong(1)).getPorts().add(new Port(rs.getLong(2), rs.getString(3), rs.getInt(4), rs.getInt(5), admin ? rs.getString(6) : null));
            }, java.util.stream.Stream.concat(batch.stream(), java.util.stream.Stream.of(admin)).toArray());
        }
    }
}
