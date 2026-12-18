package com.admin.agent;

import org.apache.catalina.Globals;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.cert.X509Certificate;
import java.util.Set;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public final class AgentIngress extends OncePerRequestFilter {
    private static final Set<String> REPORTS = Set.of("/flow/upload", "/flow/config", AgentPeers.PATH);
    private final AgentPorts ports;
    private final ObjectProvider<AgentEnrollment> enrollment;

    public AgentIngress(AgentPorts ports, ObjectProvider<AgentEnrollment> enrollment) {
        this.ports = ports;
        this.enrollment = enrollment;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getServletPath();
        boolean socket = "/system-info".equals(path);
        boolean report = REPORTS.contains(path);
        int port = request.getLocalPort();
        boolean secure = ports.secure(port);
        boolean legacy = ports.legacy(port);
        if (!secure && !legacy) {
            if (report || path.startsWith("/agent/") || (socket && !"0".equals(request.getParameter("type")))) {
                response.setStatus(403);
                return;
            }
            chain.doFilter(request, response);
            return;
        }
        response.setHeader("Cache-Control", "no-store");
        if (!path.equals(request.getRequestURI()) || (secure && !request.isSecure())
                || !(socket ? "GET" : "POST").equals(request.getMethod())
                || (socket && !"1".equals(request.getParameter("type")))) {
            response.setStatus(403);
            return;
        }
        AgentEnrollment registry = enrollment.getObject();
        AgentIdentity identity;
        if (secure) {
            if (request.getParameter("secret") != null) {
                response.setStatus(400);
                return;
            }
            if ("/agent/enroll".equals(path)) {
                exchange(request, response, registry, null);
                return;
            }
            X509Certificate[] chainCerts = (X509Certificate[]) request.getAttribute(Globals.CERTIFICATES_ATTR);
            identity = chainCerts == null || chainCerts.length == 0 ? null : registry.identify(chainCerts[0]);
            boolean active = identity != null && registry.active(identity);
            if (!active && (identity == null || (!socket && !"/agent/check".equals(path)) || !registry.pending(identity))) {
                response.setStatus(403);
                return;
            }
            if ("/agent/check".equals(path)) {
                response.getWriter().write(active ? "active" : "pending");
                return;
            }
            if ("/agent/renew".equals(path)) {
                exchange(request, response, registry, identity);
                return;
            }
        } else {
            identity = registry.legacy(request.getParameter("secret"), ports.cutoff());
        }
        if (identity == null || (!socket && !report) || (AgentPeers.PATH.equals(path) && !secure)) {
            response.setStatus(403);
            return;
        }
        if (report && (request.getContentLengthLong() < 1 || request.getContentLengthLong() >
                ("/flow/config".equals(path) ? 8L * 1024 * 1024 : 4096))) {
            response.setStatus(413);
            return;
        }
        request.setAttribute(AgentIdentity.ATTRIBUTE, identity);
        chain.doFilter(request, response);
    }

    private void exchange(HttpServletRequest request, HttpServletResponse response,
                          AgentEnrollment registry, AgentIdentity identity) throws IOException {
        if (request.getContentLengthLong() < 1 || request.getContentLengthLong() > 4096) {
            response.setStatus(413);
            return;
        }
        byte[] csr = request.getInputStream().readNBytes(4097);
        byte[] cert;
        try {
            if (identity == null) {
                String token = request.getHeader("Authorization");
                String id = request.getHeader("X-Flit-Node");
                if (token == null || !token.matches("Bearer [A-Za-z0-9_-]{43}") || id == null || !id.matches("[1-9][0-9]{0,17}")) {
                    response.setStatus(401);
                    return;
                }
                cert = registry.enroll(Long.parseLong(id), token.substring(7), csr);
            } else {
                cert = registry.renew(identity, csr);
            }
        } catch (Exception e) {
            logger.warn("节点证书请求处理失败 " + e.getClass().getSimpleName());
            response.setStatus(400);
            return;
        }
        if (cert == null) {
            response.setStatus(403);
            return;
        }
        response.setContentType("application/pkix-cert");
        response.getOutputStream().write(cert);
    }
}
