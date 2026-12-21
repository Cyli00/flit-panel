package com.admin.it;

import com.alibaba.fastjson2.JSON;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class LiveAgent implements AutoCloseable {
    private final Path dir;
    private final Path tools = Path.of(System.getenv("FLIT_AGENT_BIN"));
    private Process process;

    LiveAgent(Path dir, int port, String secret) throws IOException {
        this.dir = Files.createDirectories(dir);
        Files.writeString(dir.resolve("config.json"), JSON.toJSONString(Map.of(
                "addr", "127.0.0.1:" + port, "secret", secret, "http", 0, "tls", 0, "socks", 0)));
        Files.writeString(dir.resolve("gost.json"), "{}");
    }

    void start(boolean legacy) throws IOException {
        process = new ProcessBuilder(tools.resolve(legacy ? "old-gost" : "new-gost").toString())
                .directory(dir.toFile()).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.appendTo(dir.resolve("stderr.log").toFile())).start();
    }

    void assertRunning() {
        assertTrue(process.isAlive(), "节点进程意外结束");
    }

    String cli(Path work, String stdin, boolean success, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(tools.resolve("new-gost").toString());
        command.addAll(List.of(args));
        Process task = new ProcessBuilder(command).directory(work.toFile()).redirectErrorStream(true).start();
        try {
            try (var output = task.getOutputStream()) {
                output.write(stdin.getBytes(StandardCharsets.UTF_8));
            }
            assertTrue(task.waitFor(25, TimeUnit.SECONDS), "节点命令超时");
            String response = new String(task.getInputStream().readNBytes(2048), StandardCharsets.UTF_8).trim();
            assertEquals(success, task.exitValue() == 0, response);
            return response;
        } finally {
            task.destroyForcibly();
        }
    }

    void migrate(String bundle) throws Exception {
        Path stage = Files.createTempDirectory(dir, "stage");
        Path config = dir.resolve("config.json");
        byte[] original = Files.readAllBytes(dir.resolve("gost.json"));
        cli(stage, bundle, true, "-enroll", "-previous", config.toString());
        assertEquals("pending", cli(stage, "", true, "-check"));
        cli(stage, bundle, false, "-enroll", "-previous", config.toString());
        assertRunning();
        close();
        Files.move(stage.resolve("config.json"), config, StandardCopyOption.REPLACE_EXISTING);
        start(false);
        assertArrayEquals(original, Files.readAllBytes(dir.resolve("gost.json")));
    }

    void check(boolean active) throws Exception {
        String state = cli(dir, "", active, "-check");
        if (active) {
            assertEquals("active", state);
        }
    }

    void reload() throws Exception {
        var signal = new ProcessBuilder("kill","-HUP",String.valueOf(process.pid())).start();
        try {
            assertTrue(signal.waitFor(3,TimeUnit.SECONDS));
            assertEquals(0,signal.exitValue());
        } finally {
            signal.destroyForcibly();
        }
    }

    void renew() throws Exception {
        byte[] before = Files.readAllBytes(dir.resolve("config.json"));
        cli(dir, "", true, "-renew");
        assertFalse(java.util.Arrays.equals(before, Files.readAllBytes(dir.resolve("config.json"))));
        check(true);
    }

    @Override
    public void close() throws InterruptedException {
        if (process != null) {
            process.destroy();
            if (!process.waitFor(6, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                assertTrue(process.waitFor(3, TimeUnit.SECONDS));
            }
        }
    }

    static void assertPortClosed(int port) throws IOException {
        try (Socket client = new Socket()) {
            org.junit.jupiter.api.Assertions.assertThrows(java.net.ConnectException.class,
                    () -> client.connect(new InetSocketAddress("127.0.0.1", port), 1500));
        }
    }

    static javax.net.ssl.SSLContext trustOnly(byte[] ca) throws Exception {
        var trust = java.security.KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("ca", java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(ca)));
        var tm = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tm.init(trust);
        var context = javax.net.ssl.SSLContext.getInstance("TLSv1.3");
        context.init(new javax.net.ssl.KeyManager[0], tm.getTrustManagers(), null);
        return context;
    }

    static void rejectsMissingCertificate(int port, String service, byte[] ca) throws Exception {
        var context = trustOnly(ca);
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(service.getBytes(StandardCharsets.US_ASCII));
        try (var tcp = new Socket()) {
            tcp.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            try (var tls = (javax.net.ssl.SSLSocket) context.getSocketFactory().createSocket(tcp, "relay.flit.internal", port, true)) {
                var params = tls.getSSLParameters();
                params.setApplicationProtocols(new String[]{"flit-relay/1/" + java.util.HexFormat.of().formatHex(digest)});
                params.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(params);
                tls.setSoTimeout(2500);
                try {
                    tls.startHandshake();
                    assertEquals(-1, tls.getInputStream().read());
                } catch (javax.net.ssl.SSLException denied) {
                    assertFalse(denied instanceof javax.net.ssl.SSLPeerUnverifiedException);
                }
            }
        }
    }

    static void rejectedRoundTrip(int port, ServerSocket target) throws IOException {
        target.setSoTimeout(2500);
        try (Socket client = new Socket()) {
            client.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            client.getOutputStream().write(42);
            assertThrows(java.net.SocketTimeoutException.class, () -> {
                try (var connection = target.accept()) {
                    fail("已吊销节点仍可建立新转发连接");
                }
            });
        }
    }

    static void tcpRoundTrip(int port, ServerSocket target) throws IOException {
        target.setSoTimeout(5000);
        byte[] data = "flit-mixed".getBytes(StandardCharsets.US_ASCII);
        try (Socket client = new Socket()) {
            client.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            client.setSoTimeout(5000);
            client.getOutputStream().write(data);
            try (Socket upstream = target.accept()) {
                upstream.setSoTimeout(5000);
                assertArrayEquals(data, upstream.getInputStream().readNBytes(data.length));
                upstream.getOutputStream().write(data);
                assertArrayEquals(data, client.getInputStream().readNBytes(data.length));
            }
        }
    }

    static void udpRoundTrip(int port, DatagramSocket target) throws IOException {
        target.setSoTimeout(5000);
        byte[] data = "flit-datagram".getBytes(StandardCharsets.US_ASCII);
        try (DatagramSocket client = new DatagramSocket()) {
            client.setSoTimeout(5000);
            client.send(new DatagramPacket(data, data.length, InetAddress.getByName("127.0.0.1"), port));
            DatagramPacket received = new DatagramPacket(new byte[1024], 1024);
            target.receive(received);
            assertArrayEquals(data, java.util.Arrays.copyOf(received.getData(), received.getLength()));
            target.send(received);
            client.receive(received);
            assertArrayEquals(data, java.util.Arrays.copyOf(received.getData(), received.getLength()));
        }
    }
}
