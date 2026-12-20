package com.admin.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

@Component
final class PanelOrigins {
    private final List<String> allowed;

    PanelOrigins(@Value("${ws-allowed-origins:}") String value) {
        allowed = Arrays.stream(value.split(",")).map(String::trim).filter(s -> !s.isEmpty())
                .map(PanelOrigins::validate).distinct().toList();
    }

    List<String> allowed() {
        return allowed;
    }

    private static String validate(String origin) {
        URI uri = URI.create(origin);
        String host = uri.getHost();
        boolean local = host != null && Set.of("localhost", "127.0.0.1", "[::1]").contains(host);
        if (host == null || uri.getUserInfo() != null || uri.getPort() == 0 || uri.getPort() > 65535
                || !("https".equals(uri.getScheme()) || (local && "http".equals(uri.getScheme())))
                || !origin.equals(uri.getScheme() + "://" + uri.getRawAuthority()) || origin.endsWith(":")) {
            throw new IllegalArgumentException("WS_ALLOWED_ORIGINS 只接受完整的 HTTPS 来源或本机回环来源，不能包含路径");
        }
        return origin;
    }
}
