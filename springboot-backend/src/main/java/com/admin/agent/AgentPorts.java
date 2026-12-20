package com.admin.agent;

import org.apache.catalina.connector.Connector;
import org.apache.coyote.http11.Http11NioProtocol;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Component
public final class AgentPorts implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    private final AgentAuthority authority;
    private final int secure;
    private final int legacy;
    private final Instant cutoff;
    private Http11NioProtocol protocol;
    private SSLHostConfigCertificate server;
    private Instant rotateAt;
    private Connector legacyConnector;

    public AgentPorts(AgentAuthority authority, @Value("${agent.port:6367}") int secure,
                      @Value("${agent.legacy-port:6368}") int legacy,
                      @Value("${agent.legacy-until:}") String until) {
        this.authority = authority;
        this.secure = secure;
        this.legacy = legacy;
        this.cutoff = until.isBlank() ? Instant.EPOCH : Instant.parse(until);
        if (secure < 1 || secure > 65535 || legacy < 1 || legacy > 65535 || secure == legacy
                || cutoff.isAfter(Instant.now().plus(30, ChronoUnit.DAYS))) {
            throw new IllegalArgumentException("节点端口无效或旧协议截止时间超过 30 天");
        }
    }

    boolean secure(int port) {
        return port == secure;
    }

    boolean legacy(int port) {
        return port == legacy;
    }

    static Connector legacyListener(int port) {
        Connector listener = new Connector();
        if (!listener.setProperty("bindOnInit", "false")) {
            throw new IllegalStateException("旧协议端口无法配置为随服务停止释放");
        }
        listener.setPort(port);
        return listener;
    }

    public Instant cutoff() {
        return cutoff;
    }

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        try {
            protocol = new Http11NioProtocol();
            protocol.setSSLEnabled(true);
            protocol.setConnectionTimeout(15000);
            protocol.setMaxThreads(64);
            SSLHostConfig tls = new SSLHostConfig();
            tls.setProtocols("TLSv1.3");
            tls.setCertificateVerification("optional");
            tls.setTrustStore(authority.trustedIssuers());
            server = new SSLHostConfigCertificate(tls, SSLHostConfigCertificate.Type.EC);
            server.setCertificateKeystorePassword("");
            server.setCertificateKeystore(authority.serverKeys());
            server.setCertificateKeyAlias("server");
            rotateAt = Instant.now().plus(270, ChronoUnit.DAYS);
            tls.addCertificate(server);
            protocol.addSslHostConfig(tls);
            Connector connector = new Connector(protocol);
            connector.setPort(secure);
            connector.setScheme("https");
            connector.setSecure(true);
            factory.addAdditionalConnectors(connector);
            if (Instant.now().isBefore(cutoff)) {
                legacyConnector = legacyListener(legacy);
                factory.addAdditionalConnectors(legacyConnector);
            }
        } catch (Exception e) {
            throw new IllegalStateException("节点 TLS 初始化失败", e);
        }
    }

    @Scheduled(fixedDelay = 15000L)
    public void closeLegacyPort() throws Exception {
        if (legacyConnector != null && !Instant.now().isBefore(cutoff)) {
            legacyConnector.stop();
            legacyConnector = null;
        }
    }

    @Scheduled(fixedDelay = 86400000L)
    public void refresh() throws Exception {
        if (rotateAt != null && Instant.now().isAfter(rotateAt)) {
            server.setCertificateKeystore(authority.serverKeys());
            protocol.reloadSslHostConfigs();
            rotateAt = Instant.now().plus(270, ChronoUnit.DAYS);
        }
    }
}
