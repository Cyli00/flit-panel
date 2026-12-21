package com.admin.it;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.admin.common.task.ResetFlowAsync;
import com.admin.common.utils.JwtUtil;
import com.admin.common.utils.PasswordUtil;
import com.admin.entity.User;
import com.admin.mapper.UserMapper;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import javax.sql.DataSource;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.awaitility.Awaitility.await;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 端到端集成测试：真实 Spring Boot 面板 + 真实 MySQL + 假 gost 节点（只在本进程内）。
 * <p>
 * 需要环境变量 FLIT_IT_DB_URL，使用独立的 flit_test 数据库和 VERIFY_IDENTITY，
 * 以及 FLIT_IT_DB_USER / FLIT_IT_DB_PASSWORD。没有设置时整组测试跳过。
 * 数据库需先导入仓库根目录的 gost.sql。测试会清空业务表（保留 id=1 的管理员和 vite_config）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfEnvironmentVariable(named = "FLIT_IT_DB_URL", matches = ".+")
class PanelIT {

    private static final long GB = 1024L * 1024L * 1024L;
    private static final long FAR_FUTURE = 4102444800000L; // 2100-01-01
    private static final String NODE_SECRET = "it-node-secret-0123456789";

    private static final int LEGACY_PORT = portForTest();
    private static final String SCRIPT_DIGEST = "b".repeat(64);
    private static final int TLS_PORT = portForTest();

    private static int portForTest() {
        try (var socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        String url = System.getenv("FLIT_IT_DB_URL");
        if (!url.matches("jdbc:mysql://[a-zA-Z0-9.:-]+/flit_test[?].*")
                || !Arrays.asList(url.substring(url.indexOf('?') + 1).split("&")).contains("sslMode=VERIFY_IDENTITY")) {
            throw new IllegalArgumentException("集成测试仅允许在启用 VERIFY_IDENTITY 的 flit_test 测试库中执行");
        }
        r.add("spring.datasource.url", () -> url);
        r.add("spring.datasource.username", () -> env("FLIT_IT_DB_USER", "gost"));
        r.add("spring.datasource.password", () -> env("FLIT_IT_DB_PASSWORD", "gosttest"));
        r.add("agent.port", () -> TLS_PORT);
        r.add("flit.release", () -> "v1.3.0");
        r.add("flit.install.sha256", () -> SCRIPT_DIGEST);
        r.add("agent.legacy-port", () -> LEGACY_PORT);
        r.add("agent.legacy-until", () -> java.time.Instant.now().plusSeconds(600).toString());
        r.add("agent.pki-dir", () -> System.getProperty("java.io.tmpdir") + "/flit-test-" + TLS_PORT);
        r.add("jwt-secret", () -> "integration-test-jwt-secret");
        r.add("ws-allowed-origins", () -> "https://admin.example.test");
        r.add("ws-token-recheck-ms", () -> "0");
        r.add("ws-session-sweep-ms", () -> "500");
        r.add("log-dir", () -> env("FLIT_IT_LOG_DIR", System.getProperty("java.io.tmpdir") + "/flit-it-logs"));
    }

    private static String env(String k, String d) {
        String v = System.getenv(k);
        return v == null || v.isEmpty() ? d : v;
    }

    @LocalServerPort
    int port;
    private HttpClient client;
    private RestTestClient rest;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    UserMapper userMapper;
    @Autowired
    DataSource dataSource;
    @Autowired
    ResetFlowAsync expiry;

    FakeGostNode node;
    long nodeId;

    @BeforeEach
    void setUp() throws Exception {
        if (!"flit_test".equals(jdbc.queryForObject("SELECT DATABASE()", String.class))) {
            throw new IllegalStateException("拒绝清空非测试库");
        }
        for (String t : new String[]{"forward", "user_tunnel", "tunnel", "node", "speed_limit", "statistics_flow", "padding_scheme_config"}) {
            jdbc.update("DELETE FROM `" + t + "`");
        }
        jdbc.update("DELETE FROM `user` WHERE id <> 1");
        jdbc.update("DELETE FROM vite_config WHERE name = 'captcha_enabled'");
        long now = System.currentTimeMillis();
        nodeId = insert("INSERT INTO node(name, secret, ip, server_ip, port_sta, port_end, created_time, status) VALUES (?,?,?,?,?,?,?,1)",
                "it-node", NODE_SECRET, "127.0.0.1", "127.0.0.1", 10000, 10100, now);
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).version(HttpClient.Version.HTTP_1_1).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(30));
        rest = RestTestClient.bindToServer(factory).baseUrl("http://127.0.0.1:" + port).build();
        node = new FakeGostNode(NODE_SECRET);
        node.connect(LEGACY_PORT);
        node.clear();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (node != null) node.close();
        } finally {
            if (client != null) client.close();
        }
    }

    // ---------------------------------------------------------------- helpers

    private long insert(String sql, Object... args) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        }, kh);
        return kh.getKey().longValue();
    }

    private long tunnel(String name) {
        long now = System.currentTimeMillis();
        return insert("INSERT INTO tunnel(name, traffic_ratio, in_node_id, in_ip, out_node_id, out_ip, type, protocol, flow, created_time, updated_time, status) " +
                "VALUES (?,1.0,?,?,?,?,1,'tls',2,?,?,1)", name, nodeId, "127.0.0.1", nodeId, "127.0.0.1", now, now);
    }

    private long user(String name, String pwdHash, long flowGb, long usedBytes) {
        long now = System.currentTimeMillis();
        return insert("INSERT INTO `user`(`user`, pwd, role_id, exp_time, flow, in_flow, out_flow, flow_reset_time, num, created_time, updated_time, status) " +
                "VALUES (?,?,1,?,?,?,0,0,100,?,?,1)", name, pwdHash, FAR_FUTURE, flowGb, usedBytes, now, now);
    }

    private long userTunnel(long userId, long tunnelId, long flowGb, long usedBytes) {
        return insert("INSERT INTO user_tunnel(user_id, tunnel_id, num, flow, in_flow, out_flow, flow_reset_time, exp_time, status) " +
                "VALUES (?,?,100,?,?,0,0,?,1)", userId, tunnelId, flowGb, usedBytes, FAR_FUTURE);
    }

    private long forward(long userId, long tunnelId, int inPort) {
        long now = System.currentTimeMillis();
        return insert("INSERT INTO forward(user_id, user_name, name, tunnel_id, in_port, remote_addr, strategy, created_time, updated_time, status) " +
                "VALUES (?,?,?,?,?,?,'fifo',?,?,1)", userId, "u" + userId, "f" + inPort, tunnelId, inPort, "1.1.1.1:80", now, now);
    }

    private String adminToken() {
        User admin = userMapper.selectById(1L);
        return JwtUtil.generateToken(admin);
    }

    private JSONObject post(String path, String token, Object body) {
        var request = rest.post().uri("/" + path.replaceFirst("^/", "")).contentType(MediaType.APPLICATION_JSON);
        if (token != null) request.header("Authorization", token);
        String json = body instanceof String text ? text : JSON.toJSONString(body);
        String resp = request.body(json).exchange().returnResult(String.class).getResponseBody();
        return JSON.parseObject(resp);
    }

    private JSONObject postOk(String path, String token, Object body) {
        JSONObject result = post(path, token, body);
        assertEquals(0, result.getInteger("code"), result.getString("msg"));
        return result;
    }

    private String login(String user, String pwd) {
        Map<String, Object> b = new HashMap<>();
        b.put("username", user);
        b.put("password", pwd);
        JSONObject r = post("/api/v1/user/login", null, b);
        if (r.getIntValue("code") != 0) return null;
        return r.getJSONObject("data").getString("token");
    }

    private static String md5(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes());
        return String.format("%032x", new BigInteger(1, d));
    }

    private Set<String> pausedServices() {
        Set<String> names = new HashSet<>();
        for (FakeGostNode.Command c : node.commands()) {
            if ("PauseService".equals(c.type)) {
                JSONArray arr = c.data.getJSONArray("services");
                for (int i = 0; i < arr.size(); i++) names.add(arr.getString(i));
            }
        }
        return names;
    }

    private void uploadFlow(String serviceName) {
        assertEquals("ok", flowReport(Map.of("n", serviceName, "u", 10, "d", 10)).getResponseBody());
    }

    // ---------------------------------------------------------------- P0: 超限暂停

    @Test
    void userOverQuotaPausesEveryForwardOfTheUser() {
        long t1 = tunnel("t1"), t2 = tunnel("t2");
        long u = user("quota-user", "x", 1, 2 * GB); // 已用 2GB > 1GB 限额
        long ut1 = userTunnel(u, t1, 100, 0), ut2 = userTunnel(u, t2, 100, 0);
        long f1 = forward(u, t1, 10001), f2 = forward(u, t1, 10002), f3 = forward(u, t2, 10003);

        uploadFlow(f1 + "_" + u + "_" + ut1);

        Set<String> paused = pausedServices();
        assertTrue(paused.contains(f1 + "_" + u + "_" + ut1 + "_tcp"), paused.toString());
        assertTrue(paused.contains(f2 + "_" + u + "_" + ut1 + "_tcp"), "同隧道另一条转发没被暂停: " + paused);
        assertTrue(paused.contains(f3 + "_" + u + "_" + ut2 + "_tcp"), "其他隧道的转发没被暂停: " + paused);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM forward WHERE user_id=? AND status=1", Integer.class, u));
    }

    @Test
    void tunnelOverQuotaPausesOnlyForwardsInThatTunnel() {
        long t1 = tunnel("t1"), t2 = tunnel("t2");
        long u = user("tunnel-user", "x", 100, 0);
        long ut1 = userTunnel(u, t1, 1, 2 * GB), ut2 = userTunnel(u, t2, 100, 0);
        long f1 = forward(u, t1, 10001), f2 = forward(u, t1, 10002), f3 = forward(u, t2, 10003);

        uploadFlow(f1 + "_" + u + "_" + ut1);

        Set<String> paused = pausedServices();
        assertTrue(paused.contains(f1 + "_" + u + "_" + ut1 + "_tcp"), paused.toString());
        assertTrue(paused.contains(f2 + "_" + u + "_" + ut1 + "_tcp"), "同隧道另一条转发没被暂停: " + paused);
        assertFalse(paused.contains(f3 + "_" + u + "_" + ut2 + "_tcp"), "不该暂停其他隧道: " + paused);
        assertEquals(1, jdbc.queryForObject("SELECT status FROM forward WHERE id=?", Integer.class, f3));
    }

    // ---------------------------------------------------------------- P0: 端口并发分配

    @Test
    void legacyEndpointsOnOneNodeReserveBothPortsAndReleaseAfterFailure() {
        long t = tunnel("local-relay");
        jdbc.update("UPDATE tunnel SET type=2 WHERE id=?", t);
        jdbc.update("UPDATE node SET port_range='10001,10004' WHERE id=?", nodeId);
        var request = Map.of("name", "loop", "tunnelId", t, "remoteAddr", "example.test:80", "inPort", 10004);
        String token = adminToken();
        node.failAll("AddService", "test rejection");
        assertNotEquals(0, post("/api/v1/forward/create", token, request).getIntValue("code"));
        node.failAll("AddService", "OK");
        postOk("/api/v1/forward/create", token, request);
        assertEquals(List.of(10001, 10004), jdbc.queryForList(
                "SELECT port FROM forward_port WHERE node_id=? ORDER BY port", Integer.class, nodeId));
        assertEquals(10001, jdbc.queryForObject("SELECT out_port FROM forward WHERE tunnel_id=?", Integer.class, t));
        assertNotEquals(0, post("/api/v1/forward/create", token, request).getIntValue("code"));
    }

    @Test
    void concurrentCreatesGetDistinctPorts() throws Exception {
        long t1 = tunnel("t1");
        String token = adminToken();
        int n = 20;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<JSONObject>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                start.await();
                Map<String, Object> b = new HashMap<>();
                b.put("name", "c" + idx);
                b.put("tunnelId", t1);
                b.put("remoteAddr", "1.1.1.1:80");
                return post("/api/v1/forward/create", token, b);
            }));
        }
        start.countDown();
        for (Future<JSONObject> f : futures) {
            assertEquals(0, f.get(60, TimeUnit.SECONDS).getIntValue("code"));
        }
        pool.shutdown();
        List<Integer> ports = jdbc.queryForList("SELECT in_port FROM forward WHERE tunnel_id=?", Integer.class, t1);
        assertEquals(n, ports.size());
        Map<Integer, Long> dup = ports.stream().collect(Collectors.groupingBy(p -> p, Collectors.counting()));
        dup.values().removeIf(c -> c == 1);
        assertTrue(dup.isEmpty(), "重复端口: " + dup);
    }

    // ---------------------------------------------------------------- 安全：密码与 token

    @Test
    void legacyMd5PasswordStillLogsInAndIsUpgradedToBcrypt() throws Exception {
        user("legacy", md5("Passw0rd!"), 100, 0);
        assertNull(login("legacy", "wrong"));
        assertNotNull(login("legacy", "Passw0rd!"));
        String stored = jdbc.queryForObject("SELECT pwd FROM `user` WHERE `user`='legacy'", String.class);
        assertTrue(stored.startsWith("$fp-hs256-bcrypt$"), "登录后应升级为 BCrypt，实际: " + stored);
        assertNotNull(login("legacy", "Passw0rd!"));
        assertNull(login("legacy", "wrong"));
    }

    @Test
    void newUsersAreStoredWithBcrypt() {
        Map<String, Object> b = new HashMap<>();
        b.put("user", "fresh");
        b.put("pwd", "Fresh-pass-1");
        b.put("flow", 10);
        b.put("num", 5);
        b.put("expTime", FAR_FUTURE);
        b.put("flowResetTime", 0);
        b.put("status", 1);
        JSONObject r = post("/api/v1/user/create", adminToken(), b);
        assertEquals(0, r.getIntValue("code"), r.toJSONString());
        String stored = jdbc.queryForObject("SELECT pwd FROM `user` WHERE `user`='fresh'", String.class);
        assertTrue(stored.startsWith("$fp-hs256-bcrypt$"), stored);
        assertNotNull(login("fresh", "Fresh-pass-1"));
    }

    @Test
    void tokenStopsWorkingWhenUserIsDisabled() throws Exception {
        long u = user("to-disable", md5("Passw0rd!"), 100, 0);
        String token = login("to-disable", "Passw0rd!");
        postOk("/api/v1/user/package", token, "{}");
        jdbc.update("UPDATE `user` SET status=0 WHERE id=?", u);
        assertEquals(401, post("/api/v1/user/package", token, "{}").getIntValue("code"));
    }

    @Test
    void tokenStopsWorkingAfterPasswordChange() throws Exception {
        user("changer", md5("Passw0rd!"), 100, 0);
        String token = login("changer", "Passw0rd!");
        Map<String, Object> b = new HashMap<>();
        b.put("newUsername", "changer");
        b.put("currentPassword", "Passw0rd!");
        b.put("newPassword", "N3w-passw0rd");
        b.put("confirmPassword", "N3w-passw0rd");
        postOk("/api/v1/user/updatePassword", token, b);
        assertEquals(401, post("/api/v1/user/package", token, "{}").getIntValue("code"));
        assertNull(login("changer", "Passw0rd!"));
        assertNotNull(login("changer", "N3w-passw0rd"));
    }

    // ---------------------------------------------------------------- 审查补测：登录迁移与并发写

    /** 等到至少 n 条登录迁移的 UPDATE 正在执行（被测试持有的行锁挡住），兼容 MySQL 5.7 和 8.0 */
    private void awaitLockWaits(int n) throws Exception {
        long deadline = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < deadline) {
            Integer waits = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.processlist WHERE command = 'Query' AND info LIKE 'UPDATE user%SET pwd%'",
                    Integer.class);
            if (waits != null && waits >= n) return;
            Thread.sleep(50);
        }
        fail("等待行锁超时：登录请求没有走到迁移更新");
    }

    private int code(String path, String token) {
        return post(path, token, "{}").getIntValue("code");
    }

    @Test
    void concurrentFirstLoginsBothGetWorkingTokens() throws Exception {
        long u = user("race-login", md5("Passw0rd!"), 100, 0);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection lock = dataSource.getConnection()) {
            lock.setAutoCommit(false);
            // 持有这一行的写锁，让两次登录都校验完旧 MD5、都卡在迁移的 UPDATE 上
            lock.createStatement().executeQuery("SELECT id FROM `user` WHERE id = " + u + " FOR UPDATE").close();
            Future<String> a = pool.submit(() -> login("race-login", "Passw0rd!"));
            Future<String> b = pool.submit(() -> login("race-login", "Passw0rd!"));
            awaitLockWaits(2);
            lock.commit();
            String ta = a.get(30, TimeUnit.SECONDS), tb = b.get(30, TimeUnit.SECONDS);
            assertNotNull(ta);
            assertNotNull(tb);
            assertEquals(0, code("/api/v1/user/package", ta), "第一个 token 不能用");
            assertEquals(0, code("/api/v1/user/package", tb), "第二个 token 不能用");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void passwordResetDuringFirstLoginIsNotOverwritten() throws Exception {
        long u = user("race-reset", md5("Old-passw0rd"), 100, 0);
        String resetHash = PasswordUtil.hash("New-passw0rd");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection admin = dataSource.getConnection()) {
            admin.setAutoCommit(false);
            // 模拟管理员重置密码：先写入新哈希但不提交
            try (PreparedStatement ps = admin.prepareStatement("UPDATE `user` SET pwd = ? WHERE id = ?")) {
                ps.setString(1, resetHash);
                ps.setLong(2, u);
                ps.executeUpdate();
            }
            Future<String> oldLogin = pool.submit(() -> login("race-reset", "Old-passw0rd"));
            awaitLockWaits(1);
            admin.commit();
            assertNull(oldLogin.get(30, TimeUnit.SECONDS), "密码已被重置，旧密码这次登录不该成功");
        } finally {
            pool.shutdownNow();
        }
        assertEquals(resetHash, jdbc.queryForObject("SELECT pwd FROM `user` WHERE id=?", String.class, u),
                "重置后的新密码被登录迁移覆盖了");
        assertNull(login("race-reset", "Old-passw0rd"));
        assertNotNull(login("race-reset", "New-passw0rd"));
    }

    @Test
    void longLegacyPasswordKeepsFullLengthAfterMigration() throws Exception {
        String base = String.join("", Collections.nCopies(10, "abcdefgh")); // 80 字节
        String pwd = base + "-tail-A";
        String variant = base + "-tail-B"; // 只有第 72 字节之后不同
        user("long-pwd", md5(pwd), 100, 0);
        assertNull(login("long-pwd", variant), "迁移前就该失败");
        assertNotNull(login("long-pwd", pwd));
        assertTrue(jdbc.queryForObject("SELECT pwd FROM `user` WHERE `user`='long-pwd'", String.class)
                .startsWith("$fp-hs256-bcrypt$"));
        assertNull(login("long-pwd", variant), "迁移后第 72 字节之后的内容也必须参与校验");
        assertNotNull(login("long-pwd", pwd));
    }

    private void editDuringUncommittedWrite(String sql, String path, Map<String,Object> edit) throws Exception {
        String token = adminToken();
        try (Connection writer = dataSource.getConnection();
             ExecutorService pool = Executors.newSingleThreadExecutor()) {
            writer.setAutoCommit(false);
            try (var statement = writer.createStatement()) {
                statement.setQueryTimeout(5);
                assertEquals(1, statement.executeUpdate(sql));
            }
            Future<JSONObject> result = pool.submit(() -> post(path, token, edit));
            try {
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < until && !result.isDone() && jdbc.queryForObject(
                        "SELECT COUNT(*) FROM information_schema.processlist WHERE command='Query' AND info LIKE 'UPDATE %'",
                        Integer.class) == 0) {
                    Thread.sleep(25);
                }
                assertFalse(result.isDone());
                assertTrue(System.nanoTime() < until);
            } finally {
                writer.commit();
            }
            assertEquals(0, result.get(10, TimeUnit.SECONDS).getIntValue("code"));
        }
    }

    @Test
    void permissionEditKeepsTrafficRecordedByAnotherTransaction() throws Exception {
        long account = user("limited", md5("Passw0rd!"), 100, 0);
        long grant = userTunnel(account, tunnel("limits"), 10, 12);
        jdbc.update("UPDATE user_tunnel SET speed_id=3 WHERE id=?", grant);
        editDuringUncommittedWrite("UPDATE user_tunnel SET in_flow=810, out_flow=280 WHERE id=" + grant,
                "/api/v1/tunnel/user/update", Map.of("id", grant, "flow", 16, "num", 8,
                        "flowResetTime", 1, "expTime", FAR_FUTURE, "status", 1));
        assertEquals(810L, jdbc.queryForObject("SELECT in_flow FROM user_tunnel WHERE id=?", Long.class, grant));
        assertEquals(280L, jdbc.queryForObject("SELECT out_flow FROM user_tunnel WHERE id=?", Long.class, grant));
        assertEquals(16L, jdbc.queryForObject("SELECT flow FROM user_tunnel WHERE id=?", Long.class, grant));
        assertNull(jdbc.queryForObject("SELECT speed_id FROM user_tunnel WHERE id=?", Long.class, grant));
    }

    @Test
    void editingNodeAddressesCannotUndoRelayAuthentication() throws Exception {
        long tunnel = tunnel("addresses");
        jdbc.update("UPDATE tunnel SET type=2 WHERE id=?", tunnel);
        editDuringUncommittedWrite("UPDATE tunnel SET protocol='flit-tls' WHERE id=" + tunnel,
                "/api/v1/node/update", Map.of("id", nodeId, "name", "updated", "ip", "127.0.0.2",
                        "serverIp", "127.0.0.3", "portSta", 10000, "portEnd", 10100));
        assertEquals("flit-tls", jdbc.queryForObject("SELECT protocol FROM tunnel WHERE id=?", String.class, tunnel));
        assertEquals("127.0.0.2", jdbc.queryForObject("SELECT in_ip FROM tunnel WHERE id=?", String.class, tunnel));
        assertEquals("127.0.0.3", jdbc.queryForObject("SELECT out_ip FROM tunnel WHERE id=?", String.class, tunnel));
    }

    @Test
    void editingRelaySettingsCannotOverwriteNewNodeAddresses() throws Exception {
        long id = tunnel("locations");
        jdbc.update("UPDATE tunnel SET interface_name='eth2' WHERE id=?", id);
        editDuringUncommittedWrite("UPDATE tunnel SET in_ip='127.0.0.5',out_ip='127.0.0.6' WHERE id=" + id,
                "/api/v1/tunnel/update", Map.of("id", id, "name", "updated", "protocol", "tls",
                        "tcpListenAddr", "[::]", "udpListenAddr", "[::]", "flow", 2));
        assertEquals("127.0.0.5", jdbc.queryForObject("SELECT in_ip FROM tunnel WHERE id=?", String.class, id));
        assertEquals("127.0.0.6", jdbc.queryForObject("SELECT out_ip FROM tunnel WHERE id=?", String.class, id));
        assertNull(jdbc.queryForObject("SELECT interface_name FROM tunnel WHERE id=?", String.class, id));
    }

    @Test
    void diagnosisRequiresProbeDataAndHandlesMultipleTargets() {
        long tunnel = tunnel("probe");
        long id = forward(1, tunnel, 10001);
        jdbc.update("UPDATE forward SET remote_addr=? WHERE id=?", "[::1]:8443,example.test:80", id);
        var results = post("/api/v1/forward/diagnose", adminToken(), Map.of("forwardId", id))
                .getJSONObject("data").getJSONArray("results");
        assertEquals(2, results.size());
        assertEquals("::1", results.getJSONObject(0).getString("targetIp"));
        assertEquals(8443, results.getJSONObject(0).getIntValue("targetPort"));
        assertEquals("example.test", results.getJSONObject(1).getString("targetIp"));
        assertFalse(results.getJSONObject(0).getBoolean("success"));
        assertFalse(post("/api/v1/tunnel/diagnose", adminToken(), Map.of("tunnelId", tunnel))
                .getJSONObject("data").getJSONArray("results").getJSONObject(0).getBoolean("success"));
    }

    @Test
    void forwardEditsCannotTransferOwnership() throws Exception {
        long tunnel = tunnel("owners");
        long account = user("owner", md5("Passw0rd!"), 100, 0);
        userTunnel(account, tunnel, 100, 0);
        long id = forward(account, tunnel, 10001);
        var request = editBody(id, tunnel, "different", 10001);
        var result = post("/api/v1/forward/update", login("owner", "Passw0rd!"), request);
        assertEquals(403, result.getIntValue("code"));
        assertEquals(account, jdbc.queryForObject("SELECT user_id FROM forward WHERE id=?", Long.class, id));
        assertEquals("f10001", jdbc.queryForObject("SELECT name FROM forward WHERE id=?", String.class, id));
        request.put("userId", account);
        postOk("/api/v1/forward/update", adminToken(), request);
        assertEquals("different", jdbc.queryForObject("SELECT name FROM forward WHERE id=?", String.class, id));
    }

    @Test
    void outOfOrderEditsNeverLeaveDuplicatePorts() throws Exception {
        long t1 = tunnel("t1");
        long x = forward(1L, t1, 10001);
        String token = adminToken();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // A：只改名字、保留 10001，节点对它的回复延迟 3 秒（模拟网络延迟）
            CountDownLatch aAtNode = node.delayNext("UpdateService", 3000);
            Future<JSONObject> a = pool.submit(() -> post("/api/v1/forward/update", token,
                    editBody(x, t1, "renamed", 10001)));
            assertTrue(aAtNode.await(10, TimeUnit.SECONDS));
            // B：同一条转发改到 10002
            Future<JSONObject> b = pool.submit(() -> post("/api/v1/forward/update", token,
                    editBody(x, t1, "moved", 10002)));
            Thread.sleep(800);
            // C：新建一条转发，要 10001（若 B 已抢先保存，10001 会被当成空闲）
            Map<String, Object> c = new HashMap<>();
            c.put("name", "c");
            c.put("tunnelId", t1);
            c.put("remoteAddr", "1.1.1.1:80");
            c.put("inPort", 10001);
            post("/api/v1/forward/create", token, c);
            a.get(30, TimeUnit.SECONDS);
            b.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        List<Integer> ports = jdbc.queryForList("SELECT in_port FROM forward WHERE tunnel_id=?", Integer.class, t1);
        assertEquals(new HashSet<>(ports).size(), ports.size(), "同一节点出现重复入口端口: " + ports);
    }

    private Map<String, Object> editBody(long id, long tunnelId, String name, int inPort) {
        Map<String, Object> b = new HashMap<>();
        b.put("id", id);
        b.put("userId", 1);
        b.put("name", name);
        b.put("tunnelId", tunnelId);
        b.put("remoteAddr", "1.1.1.1:80");
        b.put("inPort", inPort);
        return b;
    }

    private EntityExchangeResult<String> flowReport(Map<String,Object> body) {
        String encrypted = new com.admin.common.utils.AESCrypto(NODE_SECRET).encrypt(JSON.toJSONString(body));
        return rest.post().uri("http://127.0.0.1:" + LEGACY_PORT + "/flow/upload?secret=" + NODE_SECRET)
                .contentType(MediaType.APPLICATION_JSON)
                .body(JSON.toJSONString(Map.of("encrypted", true, "data", encrypted)))
                .exchange().returnResult(String.class);
    }

    @Test
    void receiptReplayDoesNotBillTwiceAndStaleOrInvalidReportsCannotChangeCounters() throws Exception {
        long tunnel = tunnel("delivery");
        long user = user("delivered", "x", 100, 0);
        long grant = userTunnel(user, tunnel, 100, 0);
        long forward = forward(user, tunnel, 10001);
        String name = forward + "_" + user + "_" + grant;
        String first = "a".repeat(32);
        String second = "b".repeat(32);
        Map<String,Object> report = Map.of("n", name+"_tcp", "u", 11, "d", 5, "batch", first);
        var tasks = Executors.newFixedThreadPool(4);
        try {
            var repeats = tasks.invokeAll(Collections.nCopies(8, (Callable<String>) () -> flowReport(report).getResponseBody()), 15, TimeUnit.SECONDS);
            for (var result : repeats) {
                assertEquals("ok", result.get());
            }
        } finally {
            tasks.shutdownNow();
        }
        assertEquals(409, flowReport(Map.of("n",name+"_tcp","u",11,"d",4,"batch",first)).getStatus().value());
        assertEquals("sync:"+first, flowReport(Map.of("n",name+"_tcp","u",3,"d",2,"batch",second)).getResponseBody());
        assertEquals("ok", flowReport(Map.of("n",name+"_tcp","u",3,"d",2,"batch",second,"after",first)).getResponseBody());
        assertEquals("sync:"+second, flowReport(report).getResponseBody());
        assertEquals("ok", flowReport(Map.of("n",name+"_udp","u",1,"d",6,"batch",first)).getResponseBody());
        assertEquals(400, flowReport(Map.of("n",name+"_tls","u",1,"d",1)).getStatus().value());
        assertEquals(400, flowReport(Map.of("n",name+"_tcp","u",1.5,"d",1)).getStatus().value());
        assertEquals(403, flowReport(Map.of("n",name+"0_tcp","u",1,"d",1)).getStatus().value());
        jdbc.update("UPDATE tunnel SET in_node_id=? WHERE id=?", nodeId + 200, tunnel);
        assertEquals(403, flowReport(report).getStatus().value());
        assertEquals(26L, jdbc.queryForObject("SELECT in_flow FROM forward WHERE id=?", Long.class, forward));
        assertEquals(30L, jdbc.queryForObject("SELECT out_flow FROM user_tunnel WHERE id=?", Long.class, grant));
        assertEquals(56L, jdbc.queryForObject("SELECT in_flow+out_flow FROM user WHERE id=?", Long.class, user));
        jdbc.update("DELETE FROM forward WHERE id=?", forward);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM flow_receipt WHERE forward_id=?", Integer.class, forward));
    }

    @Test
    void overflowRollsBackReceiptAndThreeCountersTogether() {
        long tunnel = tunnel("overflow");
        long user = user("overflow-user", "x", 100, 0);
        long grant = userTunnel(user, tunnel, 100, Long.MAX_VALUE);
        long forward = forward(user, tunnel, 10002);
        String name = forward + "_" + user + "_" + grant + "_tcp";
        Map<String,Object> report = Map.of("n", name, "u", 1, "d", 8, "batch", "f".repeat(32));
        assertEquals(422, flowReport(report).getStatus().value());
        assertEquals(0L, jdbc.queryForObject("SELECT in_flow FROM forward WHERE id=?", Long.class, forward));
        assertEquals(0L, jdbc.queryForObject("SELECT out_flow FROM user WHERE id=?", Long.class, user));
        jdbc.update("UPDATE user_tunnel SET in_flow=0 WHERE id=?", grant);
        assertEquals("ok", flowReport(report).getResponseBody());
        assertEquals(16L, jdbc.queryForObject("SELECT in_flow FROM user_tunnel WHERE id=?", Long.class, grant));
    }

    @Test
    void failedPauseKeepsForwardActiveUntilNodeConfirms() {
        long t1 = tunnel("t1");
        long u = user("pause-fail", "x", 1, 2 * GB);
        long ut = userTunnel(u, t1, 100, 0);
        long f = forward(u, t1, 10001);
        node.failAll("PauseService", "pause failed on node");
        uploadFlow(f + "_" + u + "_" + ut);
        assertEquals(1, jdbc.queryForObject("SELECT status FROM forward WHERE id=?", Integer.class, f),
                "节点没暂停成功，库里不该显示已暂停");
        node.failAll("PauseService", "OK");
        uploadFlow(f + "_" + u + "_" + ut);
        assertEquals(0, jdbc.queryForObject("SELECT status FROM forward WHERE id=?", Integer.class, f));
    }

    // ---------------------------------------------------------------- 审查补测：日志与 WebSocket

    @Test
    void expiredAccountRetriesWhenOneProtocolIsMissing() {
        long tunnel = tunnel("partial");
        long user = user("expired", "x", 100, 120);
        long grant = userTunnel(user, tunnel, 100, 110);
        long forward = forward(user, tunnel, 10001);
        String name = forward + "_" + user + "_" + grant;
        jdbc.update("UPDATE `user` SET exp_time=1 WHERE id=?", user);
        node.failAll("PauseService", "service " + name + "_tcp not found");
        expiry.user();
        assertEquals(0, jdbc.queryForObject("SELECT status FROM `user` WHERE id=?", Integer.class, user));
        assertEquals(1, jdbc.queryForObject("SELECT status FROM forward WHERE id=?", Integer.class, forward));
        assertTrue(node.commands().stream().anyMatch(c -> "PauseService".equals(c.type)
                && List.of(name + "_udp").equals(c.data.getJSONArray("services"))));
        node.failAll("PauseService", "OK");
        expiry.user();
        assertEquals(0, jdbc.queryForObject("SELECT status FROM forward WHERE id=?", Integer.class, forward));
        assertEquals(120L, jdbc.queryForObject("SELECT in_flow FROM `user` WHERE id=?", Long.class, user));
    }

    @Test
    void expiredGrantWaitsForExitConfirmationAndLeavesOtherTunnelsAlone() {
        long tunnel = tunnel("expired");
        long other = tunnel("valid");
        long user = user("expiry-check", "x", 100, 20);
        long grant = userTunnel(user, tunnel, 100, 10);
        userTunnel(user, other, 100, 0);
        long first = forward(user, tunnel, 10001);
        long second = forward(user, other, 10002);
        jdbc.update("UPDATE tunnel SET type=2, out_node_id=? WHERE id=?", nodeId+999, tunnel);
        jdbc.update("UPDATE user_tunnel SET exp_time=1 WHERE id=?", grant);
        expiry.userTunnel();
        assertEquals(0, jdbc.queryForObject("SELECT status FROM user_tunnel WHERE id=?", Integer.class, grant));
        assertEquals(1, jdbc.queryForObject("SELECT status FROM forward WHERE id=?", Integer.class, first));
        jdbc.update("UPDATE tunnel SET out_node_id=? WHERE id=?", nodeId, tunnel);
        uploadFlow(first + "_" + user + "_" + grant);
        assertTrue(pausedServices().contains(first + "_" + user + "_" + grant + "_tls"));
        assertEquals(0, jdbc.queryForObject("SELECT status FROM forward WHERE id=?", Integer.class, first));
        assertEquals(1, jdbc.queryForObject("SELECT status FROM forward WHERE id=?", Integer.class, second));
    }

    @Test
    void databaseRequiresVerifiedTlsAndUsesRestrictedAccount() {
        String protocol = jdbc.queryForObject("SHOW SESSION STATUS LIKE 'Ssl_version'", (rs, i) -> rs.getString(2));
        assertTrue(Set.of("TLSv1.2", "TLSv1.3").contains(protocol));
        assertThrows(org.springframework.dao.DataAccessException.class, () ->
                jdbc.execute("CREATE TABLE should_not_be_allowed (id INT PRIMARY KEY)"));
    }

    @Test
    void unknownRoutesKeepTheirHttpStatus() {
        var missing = rest.get().uri("/missing-panel-route").exchange().returnResult(String.class);
        assertEquals(404, missing.getStatus().value());
        var method = rest.post().uri("/flow/test").contentType(MediaType.APPLICATION_JSON).body("{}").exchange().returnResult();
        assertEquals(405, method.getStatus().value());
        assertTrue(method.getResponseHeaders().getAllow().contains(org.springframework.http.HttpMethod.GET));
    }

    @Test
    void composeHealthProbeIsAvailableOnlyOnPanelPort() {
        var health = rest.get().uri("/flow/test").exchange().returnResult(String.class);
        assertEquals(200, health.getStatus().value());
        assertEquals("test", health.getResponseBody());
        String legacy = "http://127.0.0.1:" + LEGACY_PORT + "/flow/test";
        rest.get().uri(legacy).exchange().expectStatus().isEqualTo(403);
    }

    @Test
    void panelAndLegacyPortsAreIsolated() {
        String query = "/flow/upload?secret=" + NODE_SECRET;
        rest.post().uri(query).contentType(MediaType.APPLICATION_JSON).body("{}").exchange().expectStatus().isEqualTo(403);
        String legacy = "http://127.0.0.1:" + LEGACY_PORT;
        rest.post().uri(legacy + "/api/v1/node/list").contentType(MediaType.APPLICATION_JSON).body("{}").exchange().expectStatus().isEqualTo(403);
        rest.post().uri(legacy + query).contentType(MediaType.APPLICATION_JSON).body("{}").exchange().expectStatus().isEqualTo(400);
        rest.post().uri(legacy + "/agent/enroll").contentType(MediaType.APPLICATION_JSON).body("{}").exchange().expectStatus().isEqualTo(403);
    }

    @Test
    void malformedIdsAndUnknownRequestFieldsStayOutOfLogsAndErrors() {
        String marker = "private-" + UUID.randomUUID();
        String token = adminToken();
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> capture = new ListAppender<>();
        capture.start();
        root.addAppender(capture);
        try {
            var lookup = post("/api/v1/config/get", "invalid-header", Map.of("name", marker));
            assertNotNull(lookup);
            for (String path : List.of("/api/v1/node/delete", "/api/v1/node/install")) {
                JSONObject rejected = post(path, token, Map.of("id", marker));
                assertEquals(-2, rejected.getIntValue("code"));
                assertFalse(rejected.toJSONString().contains(marker));
            }
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM node WHERE id=?", Integer.class, nodeId));
        } finally {
            root.detachAppender(capture);
            capture.stop();
        }
        assertFalse(capture.list.isEmpty());
        for (ILoggingEvent event : capture.list) {
            assertFalse(event.getFormattedMessage().contains(marker));
            assertFalse(event.getFormattedMessage().contains(token));
            if (event.getThrowableProxy() != null) {
                assertFalse(ch.qos.logback.classic.spi.ThrowableProxyUtil.asString(event.getThrowableProxy()).contains(marker));
            }
        }
    }

    @Test
    void everyCaptchaTypeRendersAndAnUnsolvedChallengeCannotAuthorizeLogin() throws Exception {
        user("challenge-user", md5("Passw0rd!"), 100, 0);
        jdbc.update("DELETE FROM vite_config WHERE name IN ('captcha_enabled', 'captcha_type')");
        try {
            jdbc.update("INSERT INTO vite_config(name, value, time) VALUES ('captcha_enabled','true',0),('captcha_type','RANDOM',0)");
            assertEquals(1, post("/api/v1/captcha/check", null, "{}").getIntValue("data"));
            assertNull(login("challenge-user", "Passw0rd!"));
            Set<String> challenges = new HashSet<>();
            for (String type : List.of("SLIDER", "WORD_IMAGE_CLICK", "ROTATE", "CONCAT")) {
                jdbc.update("UPDATE vite_config SET value=? WHERE name='captcha_type'", type);
                JSONObject challenge = post("/api/v1/captcha/generate", null, "{}");
                String id = challenge.getString("id");
                assertNotNull(id, type);
                assertFalse(id.isBlank());
                assertTrue(challenges.add(id));
                JSONObject image = challenge.getJSONObject("captcha");
                assertNotNull(image);
                assertEquals(type, image.getString("type"));
                assertFalse(image.containsKey("id"));
                String data = image.getString("backgroundImage");
                assertTrue(data.startsWith("data:image/"));
                byte[] raw = Base64.getDecoder().decode(data.substring(data.indexOf(',') + 1));
                var picture = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(raw));
                assertNotNull(picture);
                assertTrue(picture.getWidth() > 0 && picture.getHeight() > 0);
                JSONObject login = post("/api/v1/user/login", null, Map.of("username", "challenge-user",
                        "password", "Passw0rd!", "captchaId", id));
                assertNotEquals(0, login.getIntValue("code"));
                assertNull(login.get("data"));
            }
            assertNotEquals(0, post("/api/v1/captcha/verify", null, "{}").getIntValue("code"));
        } finally {
            jdbc.update("DELETE FROM vite_config WHERE name IN ('captcha_enabled', 'captcha_type')");
        }
    }

    @Test
    void installCommandSecretNeverReachesLogs() throws Exception {
        useTestAgentPort();
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        String bundle;
        String token;
        try {
            var result = post("/api/v1/node/install", adminToken(), Map.of("id", nodeId));
            assertEquals(0, result.getIntValue("code"));
            String command = result.getString("data");
            assertFalse(command.contains(NODE_SECRET));
            assertFalse(result.getBooleanValue("localScript"));
            assertTrue(command.contains("releases/download/v1.3.0/install.sh"));
            assertTrue(command.contains(SCRIPT_DIGEST + "  install.sh"));
            assertTrue(command.contains("--enroll"));
            bundle = command.split("printf '%s' '")[1].split("'")[0];
            var grant = JSON.parseObject(new String(Base64.getDecoder().decode(bundle), StandardCharsets.UTF_8));
            token = grant.getString("token");
            assertNotNull(token);
            byte[] ca = Base64.getDecoder().decode(grant.getString("ca"));
            String fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(ca));
            assertEquals(fingerprint, result.getString("caFingerprint"));
            assertEquals(fingerprint, grant.getString("fingerprint"));
            assertTrue(command.contains("FLIT_CA_SHA256=" + fingerprint));
        } finally {
            root.detachAppender(appender);
        }
        assertFalse(appender.list.isEmpty(), "没有捕获到请求日志");
        for (ILoggingEvent event : appender.list) {
            String message = event.getFormattedMessage();
            assertFalse(message.contains(NODE_SECRET) || message.contains(bundle) || message.contains(token), "节点凭据进入日志");
        }
    }

    private void useTestAgentPort() {
        jdbc.update("INSERT INTO vite_config(name,value,time) VALUES ('ip',?,0) ON DUPLICATE KEY UPDATE value=VALUES(value)",
                "127.0.0.1:" + TLS_PORT);
    }

    private String invitation(long id) {
        JSONObject response = postOk("/api/v1/node/install", adminToken(), Map.of("id", id));
        String command = response.getString("data");
        return command.split("printf '%s' '")[1].split("'")[0];
    }

    @Test
    void securePortRequiresClientIdentityExceptForEnrollment() throws Exception {
        useTestAgentPort();
        byte[] data = Base64.getDecoder().decode(invitation(nodeId));
        byte[] ca = Base64.getDecoder().decode(JSON.parseObject(data).getString("ca"));
        var context = LiveAgent.trustOnly(ca);
        for (String path : List.of("/flow/upload", "/flow/config", "/agent/peer", "/agent/check",
                "/agent/renew", "/system-info?type=1", "/agent/enroll")) {
            try (var socket = new java.net.Socket()) {
                socket.connect(new java.net.InetSocketAddress("127.0.0.1", TLS_PORT), 2000);
                try (var tls = (javax.net.ssl.SSLSocket) context.getSocketFactory()
                        .createSocket(socket, "agent.flit.internal", TLS_PORT, true)) {
                    tls.setSoTimeout(4000);
                    var params = tls.getSSLParameters();
                    params.setEndpointIdentificationAlgorithm("HTTPS");
                    tls.setSSLParameters(params);
                    tls.startHandshake();
                    assertEquals("TLSv1.3", tls.getSession().getProtocol());
                    String method = path.startsWith("/system-info") ? "GET" : "POST";
                    String request = method + " " + path + " HTTP/1.1\r\nHost: agent.flit.internal\r\n"
                            + "Connection: close\r\nContent-Length: 2\r\n\r\n{}";
                    tls.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                    String expected = path.equals("/agent/enroll") ? "HTTP/1.1 401" : "HTTP/1.1 403";
                    assertEquals(expected, new String(tls.getInputStream().readNBytes(12), StandardCharsets.US_ASCII), path);
                }
            }
        }
    }

    private void offline(long id) {
        await("面板确认旧节点进程下线").pollInterval(Duration.ofMillis(100)).atMost(Duration.ofSeconds(8))
                .until(() -> jdbc.queryForObject("SELECT status FROM node WHERE id=?", Integer.class, id) == 0);
    }

    private void online(long id, LiveAgent process, String version) {
        await("真实节点上线 " + version).pollInterval(Duration.ofMillis(150)).atMost(Duration.ofSeconds(12)).until(() -> {
            process.assertRunning();
            return jdbc.queryForObject("SELECT count(*) FROM node WHERE id=? AND status=1 AND version=?",
                    Integer.class, id, version) == 1;
        });
    }

    private void migrate(long id, LiveAgent agent) throws Exception {
        agent.migrate(invitation(id));
        online(id, agent, "1.3.0");
    }

    private void enroll(long id, LiveAgent agent, java.nio.file.Path temp) throws Exception {
        agent.cli(temp, invitation(id), true, "-enroll");
        agent.start(false);
        online(id, agent, "1.3.0");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    @EnabledIfEnvironmentVariable(named = "FLIT_AGENT_BIN", matches = ".+")
    void mixedAgentsKeepExistingTunnel(boolean entryFirst, @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        useTestAgentPort();
        String inSecret = UUID.randomUUID().toString();
        String outSecret = UUID.randomUUID().toString();
        String sql = "INSERT INTO node(name, secret, ip, server_ip, port_sta, port_end, created_time, status) VALUES (?,?, '127.0.0.1','127.0.0.1',?,?,1,0)";
        long in = insert(sql, "entry", inSecret, 18000, 18010);
        long out = insert(sql, "exit", outSecret, 18100, 18110);
        long t = tunnel("mixed");
        jdbc.update("UPDATE tunnel SET type=2,in_node_id=?,out_node_id=? WHERE id=?", in, out, t);
        try (LiveAgent entry = new LiveAgent(temp.resolve("entry"), LEGACY_PORT, inSecret);
             LiveAgent exit = new LiveAgent(temp.resolve("exit"), LEGACY_PORT, outSecret);
             var echo = new java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"));
             var udp = new java.net.DatagramSocket(echo.getLocalPort(), echo.getInetAddress())) {
            entry.start(true);
            exit.start(true);
            online(in, entry, "1.2.4");
            online(out, exit, "1.2.4");
            postOk("/api/v1/forward/create", adminToken(), Map.of(
                    "name", "mixed", "tunnelId", t, "inPort", 18000, "remoteAddr", "127.0.0.1:" + echo.getLocalPort()));
            LiveAgent.tcpRoundTrip(18000, echo);
            LiveAgent.udpRoundTrip(18000, udp);
            LiveAgent first = entryFirst ? entry : exit;
            LiveAgent second = entryFirst ? exit : entry;
            long firstId = entryFirst ? in : out;
            long secondId = entryFirst ? out : in;
            Long forwardId = jdbc.queryForObject("SELECT id FROM forward WHERE tunnel_id=?", Long.class, t);
            int exitPort = jdbc.queryForObject("SELECT out_port FROM forward WHERE id=?", Integer.class, forwardId);
            postOk("/api/v1/forward/pause", adminToken(), Map.of("id", forwardId));
            migrate(firstId, first);
            first.check(true);
            Map<String, Object> switchRequest = Map.of("id", t, "protocol", "tls");
            assertNotEquals(0, post("/api/v1/tunnel/secure", adminToken(), switchRequest).getIntValue("code"));
            assertEquals("tls", jdbc.queryForObject("SELECT protocol FROM tunnel WHERE id=?", String.class, t));
            LiveAgent.assertPortClosed(18000);
            LiveAgent.assertPortClosed(exitPort);
            try (var udpProbe = new java.net.DatagramSocket(18000)) {
                assertEquals(18000, udpProbe.getLocalPort());
            }
            postOk("/api/v1/forward/resume", adminToken(), Map.of("id", forwardId));
            LiveAgent.tcpRoundTrip(18000, echo);
            LiveAgent.udpRoundTrip(18000, udp);
            migrate(secondId, second);
            LiveAgent.tcpRoundTrip(18000, echo);
            LiveAgent.udpRoundTrip(18000, udp);
            String old = "http://127.0.0.1:" + LEGACY_PORT + "/flow/config?secret=" + inSecret;
            rest.post().uri(old).contentType(MediaType.APPLICATION_JSON).body("{}").exchange().expectStatus().isEqualTo(403);
            for (int attempt = 0; attempt < 60 && jdbc.queryForObject(
                    "SELECT COUNT(*) FROM flow_receipt WHERE forward_id=?", Integer.class, forwardId) < 2; attempt++) {
                Thread.sleep(200);
            }
            assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM flow_receipt WHERE forward_id=?", Integer.class, forwardId));
            postOk("/api/v1/forward/pause", adminToken(), Map.of("id", forwardId));
            postOk("/api/v1/forward/resume", adminToken(), Map.of("id", forwardId));
            LiveAgent.tcpRoundTrip(18000, echo);
            if (entryFirst) {
                long missing = forward(1, t, 18009);
                assertNotEquals(0, post("/api/v1/tunnel/secure", adminToken(), switchRequest).getIntValue("code"));
                assertEquals("tls", jdbc.queryForObject("SELECT protocol FROM tunnel WHERE id=?", String.class, t));
                LiveAgent.tcpRoundTrip(18000, echo);
                jdbc.update("DELETE FROM forward WHERE id=?", missing);
            }
            if (!entryFirst) {
                postOk("/api/v1/forward/pause", adminToken(), Map.of("id", forwardId));
            }
            postOk("/api/v1/tunnel/secure", adminToken(), switchRequest);
            assertEquals("flit-tls", jdbc.queryForObject("SELECT protocol FROM tunnel WHERE id=?", String.class, t));
            postOk("/api/v1/tunnel/secure", adminToken(), switchRequest);
            if (!entryFirst) {
                LiveAgent.assertPortClosed(18000);
                LiveAgent.assertPortClosed(exitPort);
                postOk("/api/v1/forward/resume", adminToken(), Map.of("id", forwardId));
            }
            LiveAgent.tcpRoundTrip(18000, echo);
            LiveAgent.udpRoundTrip(18000, udp);
            entry.close();
            exit.close();
            offline(in);
            offline(out);
            exit.start(false);
            entry.start(false);
            online(in, entry, "1.3.0");
            online(out, exit, "1.3.0");
            LiveAgent.tcpRoundTrip(18000, echo);
            LiveAgent.udpRoundTrip(18000, udp);
            String bundle = invitation(nodeId);
            byte[] authority = Base64.getDecoder().decode(JSON.parseObject(Base64.getDecoder().decode(bundle)).getString("ca"));
            LiveAgent.rejectsMissingCertificate(exitPort, forwardId + "_1_0", authority);
            postOk("/api/v1/forward/create", adminToken(), Map.of(
                    "name", "verified", "tunnelId", t, "inPort", 18001, "remoteAddr", "127.0.0.1:" + echo.getLocalPort()));
            LiveAgent.tcpRoundTrip(18001, echo);
            LiveAgent.udpRoundTrip(18001, udp);
            if (entryFirst) {
                var update = editBody(forwardId, t, "edited", 18000);
                update.put("remoteAddr", "127.0.0.1:" + echo.getLocalPort());
                postOk("/api/v1/forward/update", adminToken(), update);
                LiveAgent.tcpRoundTrip(18000, echo);
                long direct = tunnel("direct");
                jdbc.update("UPDATE tunnel SET in_node_id=? WHERE id=?", in, direct);
                update.put("tunnelId", direct);
                update.put("inPort", 18002);
                try (var occupied = new java.net.ServerSocket(18002)) {
                    assertNotEquals(0, post("/api/v1/forward/update", adminToken(), update).getIntValue("code"));
                    assertEquals(t, jdbc.queryForObject("SELECT tunnel_id FROM forward WHERE id=?", Long.class, forwardId));
                    LiveAgent.tcpRoundTrip(18000, echo);
                    LiveAgent.udpRoundTrip(18000, udp);
                }
                postOk("/api/v1/forward/update", adminToken(), update);
                LiveAgent.assertPortClosed(18000);
                LiveAgent.assertPortClosed(exitPort);
                LiveAgent.tcpRoundTrip(18002, echo);
                update.put("tunnelId", t);
                update.put("inPort", 18000);
                postOk("/api/v1/forward/update", adminToken(), update);
                LiveAgent.assertPortClosed(18002);
                LiveAgent.tcpRoundTrip(18000, echo);
            }
            first.renew();
            postOk("/api/v1/node/revoke", adminToken(), Map.of("id", firstId));
            first.check(false);
            second.check(true);
            second.close();
            offline(secondId);
            second.start(false);
            online(secondId, second, "1.3.0");
            LiveAgent.rejectedRoundTrip(18000, echo);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.admin.service.PaddingPolicies paddingPolicies;

    @org.springframework.beans.factory.annotation.Autowired
    private com.admin.agent.AgentPeers peers;

    private int authorize(long from, long to, long forward, boolean padded, boolean reuse) {
        String key = jdbc.queryForObject("SELECT secret FROM node WHERE id=?",String.class,from);
        String peer = jdbc.queryForObject("SELECT secret FROM node WHERE id=?",String.class,to);
        var actor = new com.admin.agent.AgentIdentity(from,key,java.time.Instant.now().plusSeconds(60));
        return peers.verify(JSON.toJSONString(Map.of("exit",false,"peer",peer.substring(5),"service",forward+"_1_0",
                "padded",padded,"reuse",reuse)), actor).getStatusCode().value();
    }

    @Test
    void paddingControlsRequireAdminAndPreserveValidRevision() throws Exception {
        user("viewer",md5("Passw0rd!"),1,0);
        String viewer = login("viewer","Passw0rd!");
        assertEquals(403,post("/api/v1/padding/list",viewer,Map.of()).getIntValue("code"));
        String token = adminToken();
        postOk("/api/v1/padding/validate",token,Map.of("text","stop=1\n0=10-20"));
        var reply = postOk("/api/v1/padding/save",token,Map.of("name","auto","mode","random","minutes",1));
        var policy = reply.getJSONArray("data").getJSONObject(0);
        long id = policy.getLongValue("id");
        long revision = policy.getLongValue("revision");
        for (String bad : java.util.List.of("stop=2\r\n0=1-2","stop=2\n00=1-2","stop=2\n0=1-2\n1=2-3,c,c,4-5",
                "stop=2\n0=1-2\n2=1-2","stop=1\n0=3-2","stop=1\n0=1-2\n0=3-4")) {
            var edit = Map.of("id",id,"revision",revision,"name","auto","mode","custom","minutes",0,"text",bad);
            assertNotEquals(0,post("/api/v1/padding/save",token,edit).getIntValue("code"));
        }
        assertEquals(policy.getString("md5"),paddingPolicies.current(id).md5());
        jdbc.update("UPDATE padding_scheme_config SET updated_time=updated_time-61000 WHERE id=?",id);
        paddingPolicies.scheduled();
        assertNotEquals(policy.getString("md5"),paddingPolicies.current(id).md5());
        assertNotEquals(0,post("/api/v1/padding/rotate",token,Map.of("id",id,"revision",revision-61000)).getIntValue("code"));
    }

    private JSONObject rotate(String token, JSONObject policy) {
        var reply = postOk("/api/v1/padding/rotate", token, Map.of("id", policy.getLong("id"), "revision", policy.getLong("revision")));
        JSONObject next = reply.getJSONArray("data").getJSONObject(0);
        assertNotEquals(policy.getString("md5"), next.getString("md5"));
        return next;
    }

    private void awaitPadding(java.nio.file.Path directory, String text) throws Exception {
        await("节点持久化策略").atMost(Duration.ofSeconds(15)).until(() ->
                JSON.parseObject(java.nio.file.Files.readString(directory.resolve("gost.json")))
                        .getJSONArray("services").getJSONObject(0).getJSONObject("listener")
                        .getJSONObject("metadata").getString("scheme").equals(text));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false", "true,false", "true,true"})
    @EnabledIfEnvironmentVariable(named = "FLIT_AGENT_BIN", matches = ".+")
    void relayPath(boolean padded, boolean reuse, @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        useTestAgentPort();
        var agents = new java.util.ArrayList<LiveAgent>();
        long[] ids = new long[7];
        try (var echo = new java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"));
             var udp = new java.net.DatagramSocket(echo.getLocalPort(), echo.getInetAddress())) {
            for (int i = 0; i < ids.length; i++) {
                String secret = UUID.randomUUID().toString();
                int port = 19000 + i * 10;
                ids[i] = insert("INSERT INTO node(name,secret,ip,server_ip,port_sta,port_end,port_range,created_time,status) VALUES(?,?,'127.0.0.1','127.0.0.1',?,?,?,1,0)",
                        "hop" + i, secret, port, port + 8, port + "," + (port + 5) + "-" + (port + 8));
                LiveAgent agent = new LiveAgent(temp.resolve("hop" + i), LEGACY_PORT, secret);
                agents.add(agent);
                agent.start(true);
                online(ids[i], agent, "1.2.4");
                migrate(ids[i], agent);
            }
            String token = adminToken();
            var capabilities = inboundNode(token, "hop0");
            assertTrue(capabilities.getBooleanValue("ptls"));
            assertTrue(capabilities.getBooleanValue("ptlsPool"));
            JSONObject policy = null;
            if (padded) {
                var saved = postOk("/api/v1/padding/save", token, Map.of("name","test","mode","pool","poolSize",3,"minutes",0));
                policy = saved.getJSONArray("data").getJSONObject(0);
                var direct = new java.util.HashMap<String,Object>(Map.of("name","direct","type",2,"flow",1,
                        "inNodeId",ids[0],"outNodeId",ids[5]));
                for (String invalid : java.util.List.of("flit-tls","mtls","quic","ptls-pool","ptls")) {
                    direct.put("protocol",invalid);
                    assertNotEquals(0,post("/api/v1/tunnel/create",token,direct).getIntValue("code"));
                }
                direct.put("protocol","tls");
                direct.put("reuse",true);
                assertNotEquals(0,post("/api/v1/tunnel/create",token,direct).getIntValue("code"));
                direct.put("protocol","ptls");
                direct.put("paddingConfigId",policy.getLong("id"));
                direct.put("reuse",reuse);
                postOk("/api/v1/tunnel/create",token,direct);
                var created = postOk("/api/v1/tunnel/list",token,Map.of()).getJSONArray("data").getJSONObject(0);
                var exit = created.getJSONArray("hops").getJSONObject(1);
                assertEquals("ptls",exit.getString("protocol"));
                assertEquals(reuse,exit.getBooleanValue("reuse"));
                postOk("/api/v1/forward/create",token,Map.of("name","direct","tunnelId",created.getLong("id"),
                        "remoteAddr","127.0.0.1:" + echo.getLocalPort()));
                LiveAgent.tcpRoundTrip(19000,echo);
                LiveAgent.udpRoundTrip(19000,udp);
                postOk("/api/v1/forward/delete",token,Map.of("id",jdbc.queryForObject("SELECT id FROM forward",Long.class)));
                postOk("/api/v1/tunnel/delete",token,Map.of("id",created.getLong("id")));
            }
            String middle = reuse ? "mwss" : padded ? "tcp" : "wss";
            String last = reuse ? "mtcp" : "tls";
            var groups = java.util.List.of(
                    Map.of("nodes", java.util.List.of(ids[0], ids[1]), "strategy", "fifo"),
                    padded ? Map.of("nodes", java.util.List.of(ids[2], ids[3]), "strategy", "fifo", "protocol","ptls","paddingConfigId", policy.getLong("id"), "reuse", reuse)
                           : Map.of("nodes", java.util.List.of(ids[2], ids[3]), "strategy", "fifo","protocol","tcp"),
                    Map.of("nodes", java.util.List.of(ids[4]), "strategy", "round","protocol",middle),
                    Map.of("nodes", java.util.List.of(ids[5], ids[6]), "strategy", "rand","protocol",last));
            assertNotEquals(0,post("/api/v1/tunnel/create", token, Map.of("name","invalid","type",2,"flow",1,
                    "inNodeId",ids[0],"outNodeId",ids[5],"protocol","tcp","hops",groups)).getIntValue("code"));
            postOk("/api/v1/tunnel/create", token, Map.of("name","path","type",2,"flow",1,
                    "inNodeId",ids[0],"outNodeId",ids[5],"protocol",last,"hops",groups));
            var route = postOk("/api/v1/tunnel/list",token,Map.of()).getJSONArray("data").getJSONObject(0).getJSONArray("hops");
            assertEquals(middle,route.getJSONObject(2).getString("protocol"));
            assertEquals(last,route.getJSONObject(3).getString("protocol"));
            long t = jdbc.queryForObject("SELECT id FROM tunnel WHERE name='path'", Long.class);
            if (!padded) {
                jdbc.update("UPDATE chain_tunnel SET protocol='flit-tls' WHERE tunnel_id=? AND inx=1", t);
            }
            var rename = new java.util.HashMap<String,Object>(Map.of("id",t,"name","renamed","flow",1,
                    "protocol","flit-path","interfaceName",""));
            for (String protocol : java.util.List.of("tcp", "udp"))
                rename.put(protocol + "ListenAddr", jdbc.queryForObject("SELECT " + protocol + "_listen_addr FROM tunnel WHERE id=?", String.class, t));
            postOk("/api/v1/tunnel/update",token,rename);
            rename.put("interfaceName", "eth9");
            assertNotEquals(0, post("/api/v1/tunnel/update",token,rename).getIntValue("code"));
            String address = "127.0.0.1:" + echo.getLocalPort();
            assertNotEquals(0, post("/api/v1/forward/create", token, Map.of("name","gap","tunnelId",t,
                    "inPort",19002,"remoteAddr",address)).getIntValue("code"));
            postOk("/api/v1/forward/create", token, Map.of("name","path","tunnelId",t,"remoteAddr",address));
            long id = jdbc.queryForObject("SELECT id FROM forward WHERE tunnel_id=?", Long.class,t);
            assertEquals(200,authorize(ids[0],ids[2],id,padded,reuse));
            if (padded) assertEquals(403,authorize(ids[0],ids[2],id,true,!reuse));
            assertEquals(403,authorize(ids[0],ids[2],id,!padded,false));
            assertEquals(403,authorize(ids[0],ids[5],id,false,false));
            assertEquals(403,authorize(ids[3],ids[2],id,padded,reuse));
            assertEquals(7, jdbc.queryForObject("SELECT COUNT(*) FROM forward_port WHERE forward_id=?", Integer.class,id));
            var listing = postOk("/api/v1/forward/list",token,Map.of());
            var ports = listing.getJSONArray("data").getJSONObject(0).getJSONArray("ports");
            assertEquals(7, ports.size());
            assertEquals("hop2", ports.getJSONObject(2).getString("nodeName"));
            var available = post("/api/v1/tunnel/user/tunnel",token,Map.of()).getJSONArray("data");
            assertEquals("19000,19005-19008",available.getJSONObject(0).getString("inNodePortRange"));
            try (var occupied = new java.net.ServerSocket(19025)) {
                var conflict = post("/api/v1/forward/create",token,Map.of("name","busy","tunnelId",t,"remoteAddr",address));
                assertNotEquals(0,conflict.getIntValue("code"));
                assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM forward WHERE tunnel_id=?",Integer.class,t));
                LiveAgent.assertPortClosed(19055);
                LiveAgent.assertPortClosed(19045);
            }
            LiveAgent.tcpRoundTrip(19000, echo);
            LiveAgent.udpRoundTrip(19010, udp);
            if (padded) {
                try (var client = new java.net.Socket("127.0.0.1",19000)) {
                    echo.setSoTimeout(5000);
                    client.setSoTimeout(5000);
                    client.getOutputStream().write(42);
                    try (var target = echo.accept()) {
                        target.setSoTimeout(5000);
                        assertEquals(42,target.getInputStream().read());
                        policy = rotate(token, policy);
                        awaitPadding(temp.resolve("hop2"),policy.getString("text"));
                        awaitPadding(temp.resolve("hop3"),policy.getString("text"));
                        agents.get(2).reload();
                        LiveAgent.tcpRoundTrip(19000,echo);
                        client.getOutputStream().write(43);
                        assertEquals(43,target.getInputStream().read());
                        target.getOutputStream().write(44);
                        assertEquals(44,client.getInputStream().read());
                    }
                }
            }
            var action = Map.of("id",id);
            postOk("/api/v1/forward/pause", token, action);
            for (int i = 0; i < ids.length; i++) LiveAgent.assertPortClosed(19000 + i * 10);
            postOk("/api/v1/forward/resume", token, action);
            agents.get(2).close();
            offline(ids[2]);
            if (padded) policy = rotate(token,policy);
            LiveAgent.tcpRoundTrip(19010, echo);
            LiveAgent.udpRoundTrip(19000, udp);
            agents.get(2).start(false);
            online(ids[2], agents.get(2), "1.3.0");
            if (padded) awaitPadding(temp.resolve("hop2"),policy.getString("text"));
            if (padded) {
                await("等待下发确认").pollInSameThread().pollInterval(Duration.ofMillis(200)).atMost(Duration.ofSeconds(10))
                        .until(() -> postOk("/api/v1/padding/list",token,Map.of()).getJSONArray("data")
                                .getJSONObject(0).getIntValue("pending") == 0);
            }
            postOk("/api/v1/forward/update",token,Map.of("id",id,"userId",1,"name","edit","tunnelId",t,
                    "inPort",19005,"remoteAddr",address,"strategy","round"));
            if (padded) assertEquals(0,post("/api/v1/padding/list",token,Map.of()).getJSONArray("data").getJSONObject(0).getIntValue("pending"));
            LiveAgent.assertPortClosed(19000);
            LiveAgent.tcpRoundTrip(19005,echo);
            LiveAgent.udpRoundTrip(19010,udp);
            var diagnosis = postOk("/api/v1/tunnel/diagnose", token, Map.of("tunnelId",t));
            var checks = diagnosis.getJSONObject("data").getJSONArray("results");
            assertEquals(3,checks.size());
            int[] expected = {19020,19040,19050};
            for (int i = 0; i < expected.length; i++) {
                assertEquals(expected[i],checks.getJSONObject(i).getIntValue("targetPort"));
                assertTrue(checks.getJSONObject(i).getBooleanValue("success"));
            }
            postOk("/api/v1/forward/delete", token, action);
            LiveAgent.assertPortClosed(19005);
            for (int i = 0; i < ids.length; i++) LiveAgent.assertPortClosed(19000 + i * 10);
            if (!padded) {
                long owner = user("grant-owner", md5("Passw0rd!"), 100, 0);
                long grant = userTunnel(owner,t,100,0);
                var userToken = login("grant-owner", "Passw0rd!");
                postOk("/api/v1/speed-limit/create",token,Map.of("name","cap","speed",100,
                        "tunnelId",t,"tunnelName","renamed"));
                long cap = jdbc.queryForObject("SELECT id FROM speed_limit WHERE tunnel_id=?",Long.class,t);
                postOk("/api/v1/forward/create",userToken,Map.of("name","limited","tunnelId",t,"remoteAddr",address));
                var key = Map.of("id",jdbc.queryForObject("SELECT id FROM forward WHERE user_id=?",Long.class,owner));
                postOk("/api/v1/forward/pause",userToken,key);
                var update = new java.util.HashMap<String,Object>(Map.of("id",grant,"flow",100,"num",8,
                        "flowResetTime",1,"expTime",FAR_FUTURE,"status",1,"speedId",cap));
                postOk("/api/v1/tunnel/user/update",token,update);
                for (int i = 0; i < ids.length; i++) LiveAgent.assertPortClosed(19000 + i * 10);
                postOk("/api/v1/forward/resume",userToken,key);
                for (int i : java.util.List.of(0,1)) {
                    LiveAgent.tcpRoundTrip(19000 + i * 10,echo);
                    var services = JSON.parseObject(java.nio.file.Files.readString(temp.resolve("hop"+i+"/gost.json"))).getJSONArray("services");
                    assertEquals(2, services.size());
                    for (var service : services.toJavaList(JSONObject.class)) {
                        assertEquals(Long.toString(cap),service.getString("limiter"));
                        assertEquals(1,service.getJSONObject("handler").getIntValue("retries"));
                    }
                }
                update.remove("speedId");
                postOk("/api/v1/tunnel/user/update",token,update);
                postOk("/api/v1/tunnel/user/remove",token,Map.of("id",grant));
                for (int i = 0; i < ids.length; i++) LiveAgent.assertPortClosed(19000 + i * 10);
                assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM forward WHERE user_id=?",Integer.class,owner));
                userTunnel(owner,t,100,0);
                postOk("/api/v1/forward/create",userToken,Map.of("name","cleanup","tunnelId",t,"remoteAddr",address));
                agents.get(1).close();
                offline(ids[1]);
                var delete = Map.of("id", owner);
                var blocked = post("/api/v1/user/delete",token,delete);
                assertNotEquals(0,blocked.getIntValue("code"));
                assertTrue(blocked.getString("msg").contains("离线"), blocked.getString("msg"));
                LiveAgent.tcpRoundTrip(19000,echo);
                assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM forward WHERE user_id=?",Integer.class,owner));
                assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM user_tunnel WHERE user_id=?",Integer.class,owner));
                agents.get(1).start(false);
                online(ids[1],agents.get(1),"1.3.0");
                LiveAgent.tcpRoundTrip(19000,echo);
                LiveAgent.tcpRoundTrip(19010,echo);
                postOk("/api/v1/user/delete",token,delete);
                for (int i = 0; i < ids.length; i++) LiveAgent.assertPortClosed(19000 + i * 10);
            }
        } finally {
            for (LiveAgent agent : agents) agent.close();
        }
    }

    private WebSocketSession monitor(String ticket, TextWebSocketHandler handler) throws Exception {
        WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
        headers.setSecWebSocketProtocol(List.of("flit.monitor.v1", ticket));
        return new StandardWebSocketClient().execute(handler, headers,
                URI.create("ws://127.0.0.1:" + port + "/system-info?type=0")).get(5, TimeUnit.SECONDS);
    }

    @Test
    void panelApiRequiresAnExplicitCrossOriginAndKeepsSettingsPrivate() throws Exception {
        String trusted = "https://admin.example.test";
        String base = "http://127.0.0.1:" + port;
        try (var client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build()) {
            for (String origin : List.of(base, trusted, trusted + ".invalid", "null")) {
                boolean allowed = origin.equals(base) || origin.equals(trusted);
                for (boolean preflight : List.of(false, true)) {
                    var request = java.net.http.HttpRequest.newBuilder(URI.create(base + "/api/v1/node/list"))
                            .timeout(Duration.ofSeconds(5)).header("Origin", origin);
                    if (preflight) {
                        request.header("Access-Control-Request-Method", "POST")
                                .header("Access-Control-Request-Headers", "authorization, content-type")
                                .method("OPTIONS", java.net.http.HttpRequest.BodyPublishers.noBody());
                    } else {
                        request.header("Authorization", adminToken()).header("Content-Type", "application/json")
                                .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}"));
                    }
                    var reply = client.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                    assertEquals(allowed ? 200 : 403, reply.statusCode(), origin);
                    String permitted = reply.headers().firstValue("Access-Control-Allow-Origin").orElse(null);
                    if (origin.equals(trusted)) assertEquals(origin, permitted);
                    if (!allowed) assertNull(permitted);
                    if (allowed && !preflight) assertEquals(0, JSON.parseObject(reply.body()).getIntValue("code"));
                }
            }
        }
        postOk("/api/v1/config/get", null, Map.of("name", "app_name"));
        assertEquals(403, post("/api/v1/config/get", null, Map.of("name", "ip")).getIntValue("code"));
        user("settings-reader", md5("Passw0rd!"), 100, 0);
        String viewer = login("settings-reader", "Passw0rd!");
        assertEquals(403, post("/api/v1/config/list", viewer, "{}").getIntValue("code"));
        postOk("/api/v1/config/list", adminToken(), "{}");
    }

    @Test
    void monitoringRequiresAdminAndSingleUseTicket() throws Exception {
        user("viewer", md5("Passw0rd!"), 100, 0);
        String viewerToken = login("viewer", "Passw0rd!");
        assertEquals(403, post("/api/v1/node/monitor-ticket", viewerToken, "{}").getIntValue("code"));
        String token = adminToken();
        String ticket = post("/api/v1/node/monitor-ticket", token, "{}").getString("data");
        assertNotNull(ticket);
        assertNotEquals(token, ticket);
        WebSocketSession first = monitor(ticket, new TextWebSocketHandler());
        try {
            assertEquals("flit.monitor.v1", first.getAcceptedProtocol());
            try (var http = HttpClient.newHttpClient()) {
                var rejected = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(4))
                        .subprotocols("flit.monitor.v1", ticket)
                        .buildAsync(URI.create("ws://127.0.0.1:" + port + "/system-info?type=0"),
                                new java.net.http.WebSocket.Listener() {});
                var error = assertThrows(ExecutionException.class, () -> rejected.get(5, TimeUnit.SECONDS));
                var denied = assertInstanceOf(java.net.http.WebSocketHandshakeException.class, error.getCause());
                assertEquals(403, denied.getResponse().statusCode());
            }
            assertThrows(ExecutionException.class, () -> new StandardWebSocketClient()
                    .execute(new TextWebSocketHandler(), "ws://127.0.0.1:" + port
                            + "/system-info?type=0&secret=" + token).get(5, TimeUnit.SECONDS));
        } finally {
            first.close();
        }
    }

    @Test
    void idleAdminWebSocketIsClosedOnceUserIsDisabled() throws Exception {
        long u = user("ws-user", md5("Passw0rd!"), 100, 0);
        jdbc.update("UPDATE `user` SET role_id=0 WHERE id=?", u);
        String token = login("ws-user", "Passw0rd!");
        String ticket = post("/api/v1/node/monitor-ticket", token, "{}").getString("data");
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        CompletableFuture<CloseStatus> closed = new CompletableFuture<>();
        WebSocketSession ws = monitor(ticket, new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession s, TextMessage m) {
                received.add(m.getPayload());
            }

            @Override
            public void afterConnectionClosed(WebSocketSession s, CloseStatus status) {
                closed.complete(status);
            }
        });
        try {
            String report = null;
            for (int attempt = 0; attempt < 20 && report == null; attempt++) {
                node.sendRaw("{\"memory_usage\":1}");
                report = received.poll(250, TimeUnit.MILLISECONDS);
            }
            assertNotNull(report, "已授权的管理员应收到节点推送");
            JSONObject update = JSON.parseObject(report);
            assertEquals("info", update.getString("type"));
            assertEquals(nodeId, update.getLongValue("id"));
            assertEquals(1, update.getJSONObject("data").getIntValue("memory_usage"));
            jdbc.update("UPDATE `user` SET status=0 WHERE id=?", u);
            assertEquals(1008, closed.get(5, TimeUnit.SECONDS).getCode());
        } finally {
            if (ws.isOpen()) ws.close();
        }
    }

    private JSONObject inboundNode(String token, String name) {
        return post("/api/v1/node/list", token, Map.of()).getJSONArray("data").stream()
                .map(item -> (JSONObject) item).filter(item -> name.equals(item.getString("name")))
                .findFirst().orElseThrow();
    }

    private void awaitInbound(java.net.ServerSocket target, byte[] request, boolean allowed) throws Exception {
        for (int i = 0; i < 25; i++) {
            try (var client = new java.net.Socket()) {
                client.connect(new java.net.InetSocketAddress("127.0.0.1", 19000), 1500);
                client.setSoTimeout(2000);
                client.getOutputStream().write(request);
                try (var accepted = target.accept()) {
                    accepted.setSoTimeout(2000);
                    byte[] received;
                    try {
                        received = accepted.getInputStream().readNBytes(request.length);
                    } catch (java.net.SocketException reset) {
                        received = new byte[0];
                    }
                    if (received.length > 0) {
                        assertArrayEquals(request, received);
                        accepted.getOutputStream().write(42);
                        assertEquals(42, client.getInputStream().read());
                    }
                    if ((received.length > 0) == allowed) return;
                }
            }
            Thread.sleep(150);
        }
        fail("未按预期" + (allowed ? "放行" : "拦截") + "入站连接");
    }

    @Test
    @org.junit.jupiter.api.Timeout(90)
    @EnabledIfEnvironmentVariable(named = "FLIT_AGENT_BIN", matches = ".+")
    void offlineInboundPolicy(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        useTestAgentPort();
        String token = adminToken();
        var form = new HashMap<String, Object>(Map.of("name", "inbound", "ip", "127.0.0.1",
                "serverIp", "127.0.0.1", "portSta", 19000, "portEnd", 19008, "http", 1, "tls", 0, "socks", 0));
        postOk("/api/v1/node/create", token, form);
        var created = inboundNode(token, "inbound");
        long id = created.getLongValue("id");
        assertEquals(1, created.getIntValue("http"));
        form.put("id", id);
        form.put("updatedTime", created.getLong("updatedTime"));
        byte[] http = "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        byte[] socks = {5, 1, 0};
        try (var agent = new LiveAgent(temp, LEGACY_PORT, UUID.randomUUID().toString());
             var target = new java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"));
             var udp = new java.net.DatagramSocket(target.getLocalPort(), target.getInetAddress())) {
            target.setSoTimeout(2500);
            enroll(id, agent, temp);
            long t = tunnel("inbound");
            jdbc.update("UPDATE tunnel SET in_node_id=?,out_node_id=? WHERE id=?", id, id, t);
            postOk("/api/v1/forward/create", token, Map.of("name", "probe", "tunnelId", t,
                    "inPort", 19000, "remoteAddr", "127.0.0.1:" + target.getLocalPort()));
            awaitInbound(target, http, false);
            awaitInbound(target, socks, true);
            agent.close();
            offline(id);
            var unchanged = post("/api/v1/node/update", token, form);
            assertEquals(0, unchanged.getIntValue("code"));
            assertFalse(unchanged.getString("data").contains("等待"));
            form.put("updatedTime", inboundNode(token, "inbound").getLong("updatedTime"));
            form.put("tls", 1);
            var pending = post("/api/v1/node/update", token, form);
            assertEquals(0, pending.getIntValue("code"));
            assertTrue(pending.getString("data").contains("等待"));
            form.put("socks", 1);
            form.put("http", 0);
            assertNotEquals(0, post("/api/v1/node/update", token, form).getIntValue("code"));
            var saved = inboundNode(token, "inbound");
            assertEquals(0, saved.getIntValue("socks"));
            form.put("updatedTime", saved.getLong("updatedTime"));
            postOk("/api/v1/node/update", token, form);
            agent.start(false);
            online(id, agent, "1.3.0");
            awaitInbound(target, http, true);
            awaitInbound(target, socks, false);
            awaitInbound(target, new byte[]{22, 3, 1, 0, 1, 1}, false);
            assertEquals(1, inboundNode(token, "inbound").getIntValue("socks"));
            LiveAgent.udpRoundTrip(19000, udp);
            form.put("updatedTime", inboundNode(token, "inbound").getLong("updatedTime"));
            form.put("tls", 0);
            form.put("socks", 0);
            postOk("/api/v1/node/update", token, form);
            awaitInbound(target, socks, true);
            awaitInbound(target, new byte[]{22, 3, 1, 0, 1, 1}, true);
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(60)
    @EnabledIfEnvironmentVariable(named = "FLIT_AGENT_BIN", matches = ".+")
    void nodeClockIsMeasuredOnlyOnCapableAuthenticatedSessions(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        useTestAgentPort();
        String token = adminToken();
        var form = Map.of("name", "clock", "ip", "127.0.0.1", "serverIp", "127.0.0.1",
                "portSta", 19150, "portEnd", 19159);
        postOk("/api/v1/node/create", token, form);
        long id = inboundNode(token, "clock").getLongValue("id");
        String ticket = post("/api/v1/node/monitor-ticket", token, "{}").getString("data");
        var legacy = new CompletableFuture<JSONObject>();
        var measured = new CompletableFuture<JSONObject>();
        try (var ws = monitor(ticket, new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession session, TextMessage message) {
                var event = JSON.parseObject(message.getPayload());
                if (!"info".equals(event.getString("type"))) return;
                var metrics = event.getJSONObject("data");
                if (event.getLongValue("id") == nodeId) legacy.complete(metrics);
                if (event.getLongValue("id") == id && metrics.containsKey("clock"))
                    measured.complete(metrics.getJSONObject("clock"));
            }
        }); var agent = new LiveAgent(temp, LEGACY_PORT, UUID.randomUUID().toString())) {
            node.sendRaw(JSON.toJSONString(Map.of("memory_usage", 25, "clock", Map.of("offsetMs", 10000))));
            assertFalse(legacy.get(5, TimeUnit.SECONDS).containsKey("clock"));
            enroll(id, agent, temp);
            var reading = measured.get(15, TimeUnit.SECONDS);
            assertNotNull(reading.getLong("offsetMs"));
            assertNotNull(reading.getLong("rttMs"));
            long rtt = reading.getLongValue("rttMs");
            assertTrue(rtt >= 0 && rtt <= 2000);
            assertTrue(Math.abs(reading.getLongValue("offsetMs")) <= rtt / 2 + 100);
        }
    }

    @Test
    void monthlyNodeTraffic() throws Exception {
        String token = adminToken();
        String ticket = post("/api/v1/node/monitor-ticket", token, "{}").getString("data");
        BlockingQueue<JSONObject> updates = new LinkedBlockingQueue<>();
        var ws = monitor(ticket, new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession s, TextMessage m) {
                var event = JSON.parseObject(m.getPayload());
                if ("info".equals(event.getString("type"))) updates.add(event.getJSONObject("data"));
            }
        });
        try {
            var form = new HashMap<String, Object>(Map.of("id", nodeId, "name", "it-node", "ip", "127.0.0.1",
                    "serverIp", "127.0.0.1", "portSta", 10000, "portEnd", 10100, "trafficResetDay", 31));
            assertEquals(1, inboundNode(token, "it-node").getJSONObject("monthlyTraffic").getIntValue("resetDay"));
            postOk("/api/v1/node/update", token, form);
            int[][] readings = {{100, 200, 100, 0, 0}, {110, 215, 102, 10, 15},
                    {110, 215, 102, 10, 15}, {120, 10, 104, 20, 15}, {15, 7, 1, 35, 22}};
            for (var sample : readings) {
                node.sendRaw(JSON.toJSONString(Map.of("memory_usage", 10, "uptime", sample[2],
                        "bytes_transmitted", sample[0], "bytes_received", sample[1])));
                var report = updates.poll(5, TimeUnit.SECONDS);
                assertNotNull(report);
                var traffic = report.getJSONObject("monthlyTraffic");
                assertNotNull(traffic);
                assertEquals(sample[3], traffic.getLongValue("uploaded"));
                assertEquals(sample[4], traffic.getLongValue("downloaded"));
                assertEquals(31, traffic.getIntValue("resetDay"));
            }
            form.put("trafficResetDay", 15);
            postOk("/api/v1/node/update", token, form);
            var saved = inboundNode(token, "it-node").getJSONObject("monthlyTraffic");
            assertEquals(15, saved.getIntValue("resetDay"));
            assertEquals(35, saved.getLongValue("uploaded"));
            assertEquals(22, saved.getLongValue("downloaded"));
            jdbc.update("UPDATE node_traffic SET next_reset=1 WHERE node_id=?", nodeId);
            assertEquals(0, inboundNode(token, "it-node").getJSONObject("monthlyTraffic").getLongValue("uploaded"));
            node.sendRaw(JSON.toJSONString(Map.of("memory_usage", 10, "uptime", 6,
                    "bytes_transmitted", 80, "bytes_received", 55)));
            var reset = updates.poll(5, TimeUnit.SECONDS).getJSONObject("monthlyTraffic");
            assertEquals(0, reset.getLongValue("uploaded"));
            assertEquals(0, reset.getLongValue("downloaded"));
            assertTrue(reset.getLongValue("nextReset") > System.currentTimeMillis());
            node.close();
            offline(nodeId);
            assertEquals(15, inboundNode(token, "it-node").getJSONObject("monthlyTraffic").getIntValue("resetDay"));
        } finally {
            ws.close();
        }
    }

    @Test
    void connectedAndOfflineLegacyNodesMustBeRevokedBeforeDeletion() throws Exception {
        var id = Map.of("id", nodeId);
        String token = adminToken();
        assertNotEquals(0, post("/api/v1/node/delete", token, id).getIntValue("code"));
        assertEquals("legacy", inboundNode(token, "it-node").getString("management"));
        node.close();
        offline(nodeId);
        assertNotEquals(0, post("/api/v1/node/delete", token, id).getIntValue("code"));
        postOk("/api/v1/node/revoke", token, id);
        assertEquals("revoked", inboundNode(token, "it-node").getString("management"));
        postOk("/api/v1/node/revoke", token, id);
        postOk("/api/v1/node/delete", token, id);
        assertTrue(post("/api/v1/node/list", token, "{}").getJSONArray("data").isEmpty());
    }

    @Test
    void revocationPreservesReferencedNodeAndDoesNotAllowDeletion() {
        String token = adminToken();
        var id = Map.of("id", nodeId);
        tunnel("linked");
        postOk("/api/v1/node/revoke", token, id);
        assertTrue(inboundNode(token, "it-node").getBooleanValue("inUse"));
        assertNotEquals(0, post("/api/v1/node/delete", token, id).getIntValue("code"));
        assertEquals("revoked", inboundNode(token, "it-node").getString("management"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FLIT_AGENT_BIN", matches = ".+")
    void deletingAnUnboundNodeCancelsInvitationsAndReenrollmentRestoresProtection(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        useTestAgentPort();
        var token = adminToken();
        for (var name : List.of("unused", "active")) {
            var create = post("/api/v1/node/create", token, Map.of("name", name, "ip", "127.0.0.1",
                    "serverIp", "127.0.0.1", "portSta", 19110, "portEnd", 19120, "trafficResetDay", 21));
            assertEquals(0, create.getIntValue("code"));
            long id = inboundNode(token, name).getLongValue("id");
            var body = Map.of("id", id);
            assertNotEquals(0, post("/api/v1/node/revoke", token, body).getIntValue("code"));
            var dir = temp.resolve(name);
            try (var agent = new LiveAgent(dir, LEGACY_PORT, UUID.randomUUID().toString())) {
                String grant = invitation(id);
                if (name.equals("unused")) {
                    postOk("/api/v1/node/delete", token, body);
                    agent.cli(dir, grant, false, "-enroll");
                    continue;
                }
                for (int round = 0; round < 2; round++) {
                    agent.cli(dir, round == 0 ? grant : invitation(id), true, "-enroll");
                    agent.start(false);
                    online(id, agent, "1.3.0");
                    assertNotEquals(0, post("/api/v1/node/delete", token, body).getIntValue("code"));
                    agent.check(true);
                    agent.close();
                    offline(id);
                    assertNotEquals(0, post("/api/v1/node/delete", token, body).getIntValue("code"));
                    postOk("/api/v1/node/revoke", token, body);
                    agent.check(false);
                    var retained = inboundNode(token, name);
                    assertEquals("revoked", retained.getString("management"));
                    assertEquals(21, retained.getJSONObject("monthlyTraffic").getIntValue("resetDay"));
                }
                postOk("/api/v1/node/delete", token, body);
            }
        }
    }
}
