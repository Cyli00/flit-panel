package com.admin.agent;

import com.admin.entity.Node;
import com.admin.mapper.NodeMapper;
import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

@Service
public final class AgentEnrollment {
    private static final String REVOKED_LEGACY = "revoked:legacy:";
    private record Invitation(String tokenHash, String previous, Instant expires, String pending, String csrHash, byte[] cert) {}
    private final Map<Long, Invitation> invitations = new HashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final AgentAuthority authority;
    private final NodeMapper nodes;

    public AgentEnrollment(AgentAuthority authority, NodeMapper nodes) {
        this.authority = authority;
        this.nodes = nodes;
    }

    public record Grant(String bundle, String fingerprint) {}

    public synchronized Grant invite(Node node, String address) throws Exception {
        URI endpoint = URI.create("https://" + address).parseServerAuthority();
        if (address.length() > 255 || endpoint.getHost() == null || endpoint.getPort() <= 0 || endpoint.getPort() > 65535
                || endpoint.getUserInfo() != null || !address.equals(endpoint.getRawAuthority())) {
            throw new IllegalArgumentException("节点接入地址必须是主机名或 IP 和端口，IPv6 请使用方括号");
        }
        invitations.values().removeIf(i -> !Instant.now().isBefore(i.expires()));
        if (invitations.size() >= 1024 && !invitations.containsKey(node.getId())) {
            throw new IllegalStateException("待安装节点过多");
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        byte[] ca = authority.certificate();
        String fingerprint = AgentAuthority.digest(ca);
        String previous = node.getSecret();
        Node stored = nodes.selectById(node.getId());
        if (stored == null || !previous.equals(stored.getSecret()))
            throw new com.admin.common.exception.RequestRejectedException("节点接入状态已变化，请刷新重试");
        String previousDigest = previous.startsWith(REVOKED_LEGACY)
                ? previous.substring(REVOKED_LEGACY.length()) : hash(previous);
        String bundle = Base64.getEncoder().encodeToString(JSON.toJSONBytes(Map.of(
                "nodeId", node.getId(), "addr", address, "token", token, "ca", Base64.getEncoder().encodeToString(ca),
                "fingerprint", fingerprint, "previous", previousDigest)));
        invitations.put(node.getId(), new Invitation(hash(token), previous, Instant.now().plusSeconds(600), null, null, null));
        return new Grant(bundle, fingerprint);
    }

    private static String hash(String text) {
        return AgentAuthority.digest(text.getBytes(StandardCharsets.UTF_8));
    }

    synchronized byte[] enroll(long nodeId, String token, byte[] csr) throws Exception {
        Invitation invitation = current(nodeId);
        if (invitation == null || !invitation.tokenHash().equals(hash(token))) {
            return null;
        }
        String csrHash = AgentAuthority.digest(csr);
        if (invitation.pending() != null) {
            return csrHash.equals(invitation.csrHash()) ? invitation.cert() : null;
        }
        X509Certificate cert = authority.issue(nodeId, csr);
        byte[] encoded = cert.getEncoded();
        invitations.put(nodeId, new Invitation(invitation.tokenHash(), invitation.previous(), invitation.expires(),
                credential(cert), csrHash, encoded));
        return encoded;
    }

    private static String credential(X509Certificate cert) {
        return "mtls:" + AgentAuthority.digest(cert.getPublicKey().getEncoded());
    }

    private Invitation current(long id) {
        Invitation invitation = invitations.get(id);
        if (invitation != null && !Instant.now().isBefore(invitation.expires())) {
            invitations.remove(id);
            return null;
        }
        return invitation;
    }

    AgentIdentity identify(X509Certificate cert) {
        String name = cert.getSubjectX500Principal().getName();
        if (!name.matches("CN=node-[1-9][0-9]{0,17}") || !cert.getNotAfter().toInstant().isAfter(Instant.now())) {
            return null;
        }
        return new AgentIdentity(Long.parseLong(name.substring(8)), credential(cert), cert.getNotAfter().toInstant());
    }

    AgentIdentity legacy(String secret, Instant expires) {
        if (secret == null || !secret.matches("[A-Za-z0-9_-]{16,100}") || !Instant.now().isBefore(expires)) {
            return null;
        }
        var list = nodes.selectList(new QueryWrapper<Node>().eq("secret", secret).last("LIMIT 2"));
        if (list.size() != 1 || !secret.equals(list.get(0).getSecret())) {
            return null;
        }
        return new AgentIdentity(list.get(0).getId(), secret, expires);
    }

    public boolean active(AgentIdentity identity) {
        if (!Instant.now().isBefore(identity.expires())) {
            return false;
        }
        Node node = nodes.selectById(identity.nodeId());
        return node != null && identity.credential().equals(node.getSecret());
    }

    synchronized boolean pending(AgentIdentity identity) {
        Invitation invitation = current(identity.nodeId());
        if (invitation == null || !identity.credential().equals(invitation.pending())) {
            return false;
        }
        Node node = nodes.selectById(identity.nodeId());
        return node != null && Objects.equals(invitation.previous(), node.getSecret());
    }

    public synchronized boolean activate(AgentIdentity identity) {
        if (active(identity)) {
            return true;
        }
        if (identity.legacy() || !pending(identity) || !Instant.now().isBefore(identity.expires())) {
            return false;
        }
        Invitation invite = invitations.remove(identity.nodeId());
        return nodes.update(null, new UpdateWrapper<Node>().eq("id", identity.nodeId())
                .eq("secret", invite.previous()).set("secret", identity.credential())) == 1;
    }

    public synchronized boolean revoke(long id) {
        Node node = nodes.selectById(id);
        if (node == null || "unbound".equals(node.managementState())) return false;
        if ("revoked".equals(node.managementState())) return true;
        byte[] nonce = new byte[32];
        random.nextBytes(nonce);
        String revoked = "legacy".equals(node.managementState())
                ? REVOKED_LEGACY + hash(node.getSecret()) : "revoked:" + AgentAuthority.digest(nonce);
        if (nodes.update(null, new UpdateWrapper<Node>().eq("id", id).eq("secret", node.getSecret())
                .set("secret", revoked).set("status", 0)) != 1) return false;
        invitations.remove(id);
        return true;
    }

    public synchronized boolean deleteInactive(Node node) {
        if (node.requiresRevocation()) return false;
        if (nodes.delete(new QueryWrapper<Node>().eq("id", node.getId()).eq("secret", node.getSecret())) != 1)
            return false;
        invitations.remove(node.getId());
        return true;
    }

    byte[] renew(AgentIdentity identity, byte[] csr) throws Exception {
        X509Certificate cert = authority.issue(identity.nodeId(), csr);
        if (!credential(cert).equals(identity.credential()) || !active(identity)) {
            return null;
        }
        return cert.getEncoded();
    }
}
