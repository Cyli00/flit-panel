package com.admin.config;


import com.admin.common.utils.AdminSocketTickets;
import com.admin.common.utils.JwtUtil;
import com.admin.common.utils.TokenAuthChecker;
import com.admin.agent.AgentIdentity;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.support.HttpSessionHandshakeInterceptor;

import jakarta.annotation.Resource;
import java.util.Map;
import java.util.Objects;


@Configuration
public class WebSocketInterceptor extends HttpSessionHandshakeInterceptor {

    @Resource
    TokenAuthChecker tokenAuthChecker;

    @Resource
    AdminSocketTickets tickets;

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler, Exception ex) {

    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler, Map<String, Object> attributes) throws Exception {
        ServletServerHttpRequest serverHttpRequest = (ServletServerHttpRequest) request;
        String secret = serverHttpRequest.getServletRequest().getParameter("secret");
        String type = serverHttpRequest.getServletRequest().getParameter("type");
        String version = serverHttpRequest.getServletRequest().getParameter("version");
        String http = serverHttpRequest.getServletRequest().getParameter("http");
        String tls = serverHttpRequest.getServletRequest().getParameter("tls");
        String socks = serverHttpRequest.getServletRequest().getParameter("socks");
        if (Objects.equals(type, "1")) {
            Object value = serverHttpRequest.getServletRequest().getAttribute(AgentIdentity.ATTRIBUTE);
            if (!(value instanceof AgentIdentity identity) || version == null || !version.matches("[a-zA-Z0-9._-]{1,64}")
                    || !flag(http) || !flag(tls) || !flag(socks)) {
                return forbidden(response);
            }
            attributes.put("id", identity.nodeId());
            attributes.put(AgentIdentity.ATTRIBUTE, identity);
            attributes.put("nodeVersion", version);
            attributes.put("ptls", !identity.legacy() && "1".equals(serverHttpRequest.getServletRequest().getParameter("ptls")));
            attributes.put("ptlsPool", !identity.legacy() && "1".equals(serverHttpRequest.getServletRequest().getParameter("ptlsPool")));
            attributes.put("clockProbe", !identity.legacy() && "1".equals(serverHttpRequest.getServletRequest().getParameter("clockProbe")));
            attributes.put("http",http);
            attributes.put("tls",tls);
            attributes.put("socks",socks);
        } else {
            if (!"0".equals(type) || secret != null) {
                return forbidden(response);
            }
            WebSocketHttpHeaders headers = new WebSocketHttpHeaders(request.getHeaders());
            var protocols = headers.getSecWebSocketProtocol();
            if (protocols.size() != 2 || !AdminSocketTickets.PROTOCOL.equals(protocols.get(0))) {
                return forbidden(response);
            }
            String token = tickets.redeem(protocols.get(1), headers.getOrigin());
            if (token == null || !tokenAuthChecker.isActive(token) || JwtUtil.getRoleIdFromToken(token) != 0) {
                return forbidden(response);
            }
            attributes.put("id", JwtUtil.getUserIdFromToken(token));
            attributes.put("authToken", token);
            attributes.put("authCheckedAt", System.currentTimeMillis());
        }
        attributes.put("type", type);
        return true;
    }

    private boolean forbidden(ServerHttpResponse response) {
        response.setStatusCode(HttpStatus.FORBIDDEN);
        return false;
    }

    private boolean flag(String value) {
        return "0".equals(value) || "1".equals(value);
    }

}
