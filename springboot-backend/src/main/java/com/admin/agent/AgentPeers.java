package com.admin.agent;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class AgentPeers {
    public static final String PROTOCOL = "flit-tls";
    public static final String POOL = "ptls-pool";
    static final String PATH = "/agent/peer";
    private final JdbcTemplate jdbc;

    @PostMapping(PATH)
    public ResponseEntity<String> verify(@RequestBody String raw,
                                         @RequestAttribute(AgentIdentity.ATTRIBUTE) AgentIdentity identity) {
        JSONObject request;
        try {
            request = JSON.parseObject(raw);
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().build();
        }
        if (request == null || !(request.get("exit") instanceof Boolean exit)
                || !(request.get("peer") instanceof String peer) || !peer.matches("[a-f0-9]{64}")
                || !(request.get("service") instanceof String service)
                || !service.matches("[1-9][0-9]{0,9}_[1-9][0-9]{0,9}_(0|[1-9][0-9]{0,9})")) {
            return ResponseEntity.badRequest().build();
        }
        String[] parts = service.split("_");
        boolean padded = Boolean.TRUE.equals(request.get("padded"));
        if (request.containsKey("reuse") && !(request.get("reuse") instanceof Boolean)) return ResponseEntity.badRequest().build();
        boolean reuse = Boolean.TRUE.equals(request.get("reuse"));
        if (reuse && !padded) return ResponseEntity.badRequest().build();
        String incoming = exit ? "mtls:" + peer : identity.credential();
        String outgoing = exit ? identity.credential() : "mtls:" + peer;
        Integer matches = jdbc.queryForObject("""
                SELECT COUNT(*) FROM `forward` f
                JOIN tunnel t ON t.id=f.tunnel_id
                JOIN node i ON BINARY i.secret=?
                JOIN node o ON BINARY o.secret=?
                JOIN `user` u ON u.id=f.user_id
                LEFT JOIN user_tunnel g ON g.user_id=f.user_id AND g.tunnel_id=t.id
                WHERE f.id=? AND f.user_id=? AND f.status=1 AND t.status=1 AND t.type=2
                  AND i.id<>o.id AND (
                    (t.protocol=? AND NOT ? AND i.id=t.in_node_id AND o.id=t.out_node_id) OR
                    (t.protocol='flit-path' AND EXISTS (
                        SELECT 1 FROM chain_tunnel a JOIN chain_tunnel b ON a.tunnel_id=b.tunnel_id AND b.inx=a.inx+1
                        WHERE a.tunnel_id=t.id AND a.node_id=i.id AND b.node_id=o.id AND b.protocol=?)))
                  AND IF(?,o.id,i.id)=? AND u.status=1
                  AND ((u.role_id=0 AND IFNULL(g.id,0)=?)
                     OR (g.id=? AND g.status=1 AND g.exp_time>? AND u.exp_time>?))
                """, Integer.class, incoming, outgoing, parts[0], parts[1], PROTOCOL, padded,
                reuse ? POOL : padded ? "ptls" : PROTOCOL, exit, identity.nodeId(),
                parts[2], parts[2], System.currentTimeMillis(), System.currentTimeMillis());
        return Integer.valueOf(1).equals(matches) ? ResponseEntity.ok("ok") : ResponseEntity.status(403).build();
    }
}
