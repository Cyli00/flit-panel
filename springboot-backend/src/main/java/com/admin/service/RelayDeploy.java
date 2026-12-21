package com.admin.service;

import com.admin.common.dto.GostDto;
import com.admin.common.exception.RequestRejectedException;
import com.admin.common.lang.R;
import com.admin.common.utils.GostUtil;
import com.admin.common.utils.WebSocketServer;
import com.admin.entity.Forward;
import com.admin.entity.Node;
import com.admin.entity.Tunnel;
import com.admin.entity.UserTunnel;
import com.admin.mapper.NodeMapper;
import com.alibaba.fastjson2.JSONObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.function.Supplier;

@Service
@Slf4j
@RequiredArgsConstructor
public class RelayDeploy {
    private final RelayPaths paths;
    private final NodeMapper nodes;
    private final PaddingPolicies policies;

    private Map<String,Object> transport(Tunnel tunnel, RelayPaths.Hop hop) {
        if (!RelayPaths.managed(tunnel)) return Map.of("type", tunnel.getProtocol());
        if (hop.paddingConfigId() == null) return Map.of("type", "flit-tls");
        return Map.of("type", hop.transport(), "metadata", Map.of("scheme", policies.current(hop.paddingConfigId()).text()));
    }

    private record DeleteServices(List<String> names) {}
    private record Replacement(Object update, Object create) {}

    static final class UncertainCommit extends RuntimeException {
        UncertainCommit(String reason) { super(reason); }
    }

    record Step(long node, String action, Object body, String reverse, Object previous) {
        void invoke(boolean rollback) {
            String type = rollback ? reverse : action;
            Object request = rollback ? previous : body;
            GostDto reply;
            if (request instanceof DeleteServices delete) {
                reply = GostUtil.deleteServices(node, delete.names());
            } else if (request instanceof Replacement change) {
                reply = WebSocketServer.send_msg(node, change.update, type);
                if (reply.getMsg().endsWith(" not found"))
                    reply = WebSocketServer.send_msg(node, change.create, type.replace("Update", "Add"));
            } else {
                reply = WebSocketServer.send_msg(node, request, type);
            }
            if (reply == null || !"OK".equals(reply.getMsg()) &&
                    !(type.equals("DeleteChains") && reply.getMsg() != null && reply.getMsg().endsWith(" not found")))
                throw new RequestRejectedException("节点 " + node + " 执行 " + type + " 失败：" +
                        (reply == null ? "无响应" : reply.getMsg()));
        }

        private Replacement replacement() {
            return new Replacement(action.equals("AddChains")
                    ? Map.of("chain", ((Map<?,?>) previous).get("chain"), "data", body) : body, body);
        }

        Step updateFrom(Step before) {
            String update = action.replace("Add", "Update");
            return new Step(node, update, replacement(), update, before.replacement());
        }

        Step inverse() {
            return new Step(node, reverse, previous, action, body);
        }
    }

    private static R execute(List<Step> steps, Supplier<R> commit) {
        return execute(steps, commit, 60, 60);
    }

    static R execute(List<Step> steps, Supplier<R> commit, int timeout, int rollbackTimeout) {
        var done = new ArrayDeque<Step>();
        long deadline = System.nanoTime() + timeout * 1_000_000_000L;
        try {
            for (Step step : steps) {
                if (System.nanoTime() > deadline || Thread.currentThread().isInterrupted())
                    throw new RequestRejectedException("链路操作超时");
                done.push(step);
                step.invoke(false);
            }
            R result = commit.get();
            if (result.getCode() != 0) throw new RequestRejectedException(result.getMsg());
            return result;
        } catch (UncertainCommit unknown) {
            return R.err(unknown.getMessage());
        } catch (RuntimeException error) {
            boolean restored = true;
            long rollbackDeadline = System.nanoTime() + rollbackTimeout * 1_000_000_000L;
            for (Step step : done) {
                if (System.nanoTime() >= rollbackDeadline || Thread.currentThread().isInterrupted()) {
                    restored = false;
                    break;
                }
                try {
                    step.invoke(true);
                } catch (RuntimeException failure) {
                    log.warn("链路回滚失败，节点 {}，操作 {}", step.node, step.reverse);
                    restored = false;
                }
            }
            if (!(error instanceof RequestRejectedException)) log.error("保存链路失败", error);
            String reason = error instanceof RequestRejectedException ? error.getMessage() : "保存链路失败";
            return R.err(reason + (restored ? "" : "，部分节点未确认回滚，请核查"));
        }
    }

    private Map<String,Object> chain(Tunnel t, Forward f, String name, RelayPaths.Hop next,
                                     Map<Long,Integer> ports, Map<Long,Node> members) {
        boolean managed = RelayPaths.managed(t);
        var targets = new ArrayList<JSONObject>();
        var dialer = new JSONObject(transport(t, next));
        if ("quic".equals(t.getProtocol())) dialer.put("metadata", Map.of("keepAlive", true, "ttl", "10s"));
        Map<String,Object> connector = next.paddingConfigId() == null ? Map.of("type","relay")
                : Map.of("type","relay","metadata",Map.of("nodelay",true,"connectTimeout","10s"));
        for (long id : next.nodes()) {
            String host = managed ? members.get(id).getServerIp() : t.getOutIp();
            if (host == null || host.isBlank()) throw new RequestRejectedException("缺少下游地址");
            if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
            int port = managed ? ports.get(id) : f.getOutPort();
            var node = JSONObject.of("name", "node-" + name, "addr", host + ":" + port,
                    "connector", connector, "dialer", dialer);
            if (!managed && t.getInterfaceName() != null && !t.getInterfaceName().isBlank())
                node.put("interface", t.getInterfaceName());
            targets.add(node);
        }
        var hop = JSONObject.of("name", "hop-" + name, "nodes", targets);
        if (managed) hop.put("selector", Map.of("strategy", next.strategy(), "maxFails", 1, "failTimeout", 15_000_000_000L));
        return Map.of("name", name + "_chains", "hops", List.of(hop));
    }

    private List<JSONObject> entry(Forward f, Tunnel t, String name, Integer limit, int port, int retries) {
        String network = RelayPaths.managed(t) ? t.getInterfaceName() : t.getType() == 1 ? f.getInterfaceName() : null;
        return List.of("tcp", "udp").stream().map(type -> {
            var config = GostUtil.createServiceConfig(name, port, limit, f.getRemoteAddr(),
                    type, t.getType(), t, f.getStrategy(), network);
            if (RelayPaths.managed(t)) config.getJSONObject("handler").put("retries", retries);
            return config;
        }).toList();
    }

    public R changeLimit(List<Forward> forwards, Tunnel t, UserTunnel grant, Integer limit, Supplier<R> commit) {
        var steps = new ArrayList<Step>();
        var hops = paths.route(t);
        var entries = hops.getFirst().nodes();
        int retries = hops.size() > 1 ? hops.get(1).nodes().size() - 1 : 0;
        for (var f : forwards) {
            if (f.getStatus() == 0) continue;
            String name = f.getId() + "_" + f.getUserId() + "_" + grant.getId();
            var ports = RelayPaths.managed(t) ? paths.ports(f.getId()) : Map.of(t.getInNodeId(), f.getInPort());
            for (long node : entries) {
                Integer port = ports.get(node);
                if (port == null) return R.err("缺少入口端口映射");
                steps.add(new Step(node, "UpdateService", entry(f,t,name,limit,port,retries),
                        "UpdateService", entry(f,t,name,grant.getSpeedId(),port,retries)));
            }
        }
        return execute(steps, commit);
    }

    private List<Step> plan(Forward f, Tunnel t, String name, Integer limit, Map<Long,Integer> ports) {
        var hops = paths.route(t);
        boolean managed = RelayPaths.managed(t);
        if (!managed && hops.size() > 1 && f.getOutPort() == null)
            throw new RequestRejectedException("缺少出口端口映射");
        Map<Long,Node> members = new HashMap<>();
        for (var hop : hops) for (long id : hop.nodes()) {
            Node node = nodes.selectById(id);
            if (node == null || (managed && !ports.containsKey(id)))
                throw new RequestRejectedException("缺少节点或端口映射");
            members.put(id, node);
        }
        var result = new ArrayList<Step>();
        for (int i = hops.size() - 1; i >= 0; i--) {
            boolean exit = i == hops.size() - 1;
            int retries = exit ? 0 : hops.get(i + 1).nodes().size() - 1;
            for (long id : hops.get(i).nodes()) {
                if (!exit) {
                    result.add(new Step(id, "AddChains", chain(t, f, name, hops.get(i + 1), ports, members),
                            "DeleteChains", Map.of("chain", name + "_chains")));
                }
                List<JSONObject> services = new ArrayList<>();
                if (i == 0) {
                    services.addAll(entry(f, t, name, limit, managed ? ports.get(id) : f.getInPort(), retries));
                } else {
                    JSONObject service = new JSONObject();
                    service.put("name", name + "_tls");
                    service.put("addr", ":" + (managed ? ports.get(id) : f.getOutPort()));
                    service.put("listener", transport(t, hops.get(i)));
                    var handler = new JSONObject();
                    handler.put("type", "relay");
                    if (hops.get(i).paddingConfigId() != null)
                        handler.put("metadata", Map.of("nodelay",true));
                    if (!exit) {
                        handler.put("chain", name + "_chains");
                        handler.put("retries", retries);
                    } else if (f.getInterfaceName() != null && !f.getInterfaceName().isBlank()) {
                        service.put("metadata", Map.of("interface", f.getInterfaceName()));
                    }
                    service.put("handler", handler);
                    service.put("forwarder", GostUtil.createForwarder(exit ? f.getRemoteAddr() : "127.0.0.1:0",
                            exit ? f.getStrategy() : "fifo"));
                    services.add(service);
                }
                result.add(new Step(id, "AddService", services, "DeleteService",
                        new DeleteServices(services.stream().map(s -> s.getString("name")).toList())));
            }
        }
        return result;
    }

    private Map<Long,Integer> ports(Forward f, Tunnel t) {
        return RelayPaths.managed(t) ? paths.ports(f.getId()) : Map.of();
    }

    public R create(Forward f, Tunnel t, String name, Integer limiter) {
        if (RelayPaths.managed(t)) paths.validate(paths.route(t), t);
        return execute(plan(f, t, name, limiter, ports(f,t)), R::ok);
    }

    public R edit(Forward before, Forward after, Tunnel t, String name, Integer limiter, Supplier<R> commit) {
        boolean managed = RelayPaths.managed(t);
        if (managed && before.getStatus() != 1) return R.err("请先恢复链路，再编辑转发");
        var ports = ports(before,t);
        var old = plan(before, t, name, limiter, ports);
        if (managed) ports.put(t.getInNodeId(), after.getInPort());
        var updated = plan(after, t, name, limiter, ports);
        List<Step> changes = new ArrayList<>();
        for (int i = 0; i < old.size(); i++) {
            var step = updated.get(i);
            if (!managed || !step.body.equals(old.get(i).body))
                changes.add(step.updateFrom(old.get(i)));
        }
        R result = execute(changes, commit);
        if (result.getCode() != 0 && before.getStatus() == 0 && !pauseAll(t, name))
            return R.err("编辑失败，部分节点未确认暂停");
        return result;
    }

    public R move(Forward before, Tunnel from, String oldName, Integer oldLimit,
                  Forward after, Tunnel to, String name, Integer limit, Supplier<R> commit) {
        if (RelayPaths.managed(from) || RelayPaths.managed(to)) return R.err("跨链路迁移请先创建新转发");
        var steps = new ArrayList<Step>();
        for (var step : plan(before, from, oldName, oldLimit, Map.of()).reversed()) steps.add(step.inverse());
        steps.addAll(plan(after, to, name, limit, Map.of()));
        R result = execute(steps, commit);
        if (result.getCode() != 0 && before.getStatus() == 0 && !pauseAll(from, oldName))
            return R.err("迁移失败，部分节点未确认暂停");
        return result;
    }

    public R remove(Forward f, Tunnel t, String name, Integer limiter, Supplier<R> commit) {
        return remove(Map.of(name, f), t, limiter, commit);
    }

    public R remove(Map<String,Forward> forwards, Tunnel t, Integer limiter, Supplier<R> commit) {
        List<Step> steps = new ArrayList<>();
        for (var item : forwards.entrySet()) {
            Forward f = item.getValue();
            for (var step : plan(f, t, item.getKey(), limiter, ports(f,t)).reversed())
                steps.add(step.inverse());
        }
        R result = execute(steps, commit);
        if (result.getCode() != 0) {
            boolean paused = true;
            for (var item : forwards.entrySet())
                if (item.getValue().getStatus() == 0) paused &= pauseAll(t, item.getKey());
            if (!paused) return R.err("删除未完成，部分节点未确认暂停");
        }
        return result;
    }

    public R status(Forward f, Tunnel t, String name, boolean resume, UserTunnel grant, Supplier<R> commit) {
        var steps = new ArrayList<Step>();
        var hops = paths.route(t);
        var ports = resume && grant != null ? ports(f,t) : null;
        for (var hop : hops) {
            boolean first = hop == hops.getFirst();
            var services = first ? List.of(name + "_tcp", name + "_udp") : List.of(name + "_tls");
            var request = Map.of("services", services);
            for (long node : hop.nodes()) {
                if (first && ports != null) {
                    var config = entry(f,t,name,grant.getSpeedId(),RelayPaths.managed(t) ? ports.get(node) : f.getInPort(),
                            hops.size() > 1 ? hops.get(1).nodes().size() - 1 : 0);
                    steps.add(new Step(node, "UpdateService", config, "PauseService", request));
                } else {
                    var pause = new Step(node, "PauseService", request, "ResumeService", request);
                    steps.add(resume ? pause.inverse() : pause);
                }
            }
        }
        return execute(resume ? steps.reversed() : steps, commit);
    }

    public boolean pauseAll(Tunnel t, String name) {
        boolean ok = true;
        var hops = paths.route(t);
        for (var hop : hops) for (long id : hop.nodes())
            ok &= hop == hops.getFirst() ? GostUtil.pauseEntryConfirmed(id, name)
                    : GostUtil.pauseConfirmed(GostUtil.PauseRemoteService(id, name), name + "_tls");
        return ok;
    }
}
