package com.admin.agent;

import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertThrows;

class AgentPortsTest {
    @Test
    void stoppingLegacyListenerStopsAcceptingTcpConnections(@TempDir Path directory) throws Exception {
        var server = new Tomcat();
        server.setBaseDir(directory.toString());
        var listener = AgentPorts.legacyListener(0);
        if (!listener.setProperty("address", "127.0.0.1")) {
            throw new IllegalStateException("测试端口必须绑定到回环地址");
        }
        server.setConnector(listener);
        try {
            server.start();
            var endpoint = new InetSocketAddress("127.0.0.1", listener.getLocalPort());
            try (var client = new Socket()) {
                client.connect(endpoint, 2000);
            }
            listener.stop();
            try (var client = new Socket()) {
                assertThrows(ConnectException.class, () -> client.connect(endpoint, 3000));
            }
        } finally {
            try {
                server.stop();
            } finally {
                server.destroy();
            }
        }
    }
}
