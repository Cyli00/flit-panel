package com.admin.it;

import com.admin.common.utils.JwtUtil;
import com.admin.entity.User;
import com.admin.mapper.UserMapper;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 端到端集成测试：真实 Spring Boot 面板 + 真实 MySQL + 假 gost 节点（只在本进程内）。
 * <p>
 * 需要环境变量 FLIT_IT_DB_URL（例如 jdbc:mysql://127.0.0.1:13306/gost?useSSL=false&allowPublicKeyRetrieval=true），
 * 以及 FLIT_IT_DB_USER / FLIT_IT_DB_PASSWORD。没有设置时整组测试跳过。
 * 数据库需先导入仓库根目录的 gost.sql。测试会清空业务表（保留 id=1 的管理员和 vite_config）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfEnvironmentVariable(named = "FLIT_IT_DB_URL", matches = ".+")
class PanelIT {

    private static final long GB = 1024L * 1024L * 1024L;
    private static final long FAR_FUTURE = 4102444800000L; // 2100-01-01
    private static final String NODE_SECRET = "it-node-secret-0123456789";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> System.getenv("FLIT_IT_DB_URL"));
        r.add("spring.datasource.username", () -> env("FLIT_IT_DB_USER", "gost"));
        r.add("spring.datasource.password", () -> env("FLIT_IT_DB_PASSWORD", "gosttest"));
        r.add("jwt-secret", () -> "integration-test-jwt-secret");
        r.add("log-dir", () -> env("FLIT_IT_LOG_DIR", System.getProperty("java.io.tmpdir") + "/flit-it-logs"));
    }

    private static String env(String k, String d) {
        String v = System.getenv(k);
        return v == null || v.isEmpty() ? d : v;
    }

    @LocalServerPort
    int port;
    @Autowired
    TestRestTemplate rest;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    UserMapper userMapper;

    FakeGostNode node;
    long nodeId;

    @BeforeEach
    void setUp() throws Exception {
        for (String t : new String[]{"forward", "user_tunnel", "tunnel", "node", "speed_limit", "statistics_flow"}) {
            jdbc.update("DELETE FROM `" + t + "`");
        }
        jdbc.update("DELETE FROM `user` WHERE id <> 1");
        jdbc.update("DELETE FROM vite_config WHERE name = 'captcha_enabled'");
        long now = System.currentTimeMillis();
        nodeId = insert("INSERT INTO node(name, secret, ip, server_ip, port_sta, port_end, created_time, status) VALUES (?,?,?,?,?,?,?,1)",
                "it-node", NODE_SECRET, "127.0.0.1", "127.0.0.1", 10000, 10100, now);
        node = new FakeGostNode(NODE_SECRET);
        node.connect(port);
        node.clear();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (node != null) node.close();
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
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) h.set("Authorization", token);
        String json = body instanceof String ? (String) body : JSON.toJSONString(body);
        String resp = rest.postForObject("/" + path.replaceFirst("^/", ""), new HttpEntity<>(json, h), String.class);
        return JSON.parseObject(resp);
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
        JSONObject body = new JSONObject();
        body.put("n", serviceName);
        body.put("u", 10);
        body.put("d", 10);
        String resp = rest.postForObject("/flow/upload?secret=" + NODE_SECRET,
                new HttpEntity<>(body.toJSONString(), jsonHeaders()), String.class);
        assertEquals("ok", resp);
    }

    private HttpHeaders jsonHeaders() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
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
        assertTrue(stored.startsWith("$2"), "登录后应升级为 BCrypt，实际: " + stored);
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
        assertTrue(stored.startsWith("$2"), stored);
        assertNotNull(login("fresh", "Fresh-pass-1"));
    }

    @Test
    void tokenStopsWorkingWhenUserIsDisabled() throws Exception {
        long u = user("to-disable", md5("Passw0rd!"), 100, 0);
        String token = login("to-disable", "Passw0rd!");
        assertEquals(0, post("/api/v1/user/package", token, "{}").getIntValue("code"));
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
        assertEquals(0, post("/api/v1/user/updatePassword", token, b).getIntValue("code"));
        assertEquals(401, post("/api/v1/user/package", token, "{}").getIntValue("code"));
        assertNull(login("changer", "Passw0rd!"));
        assertNotNull(login("changer", "N3w-passw0rd"));
    }

    @Test
    void subStoreAcceptsBcryptPassword() throws Exception {
        user("sub", md5("Passw0rd!"), 100, 0);
        assertNotNull(login("sub", "Passw0rd!")); // 触发升级
        String r = rest.getForObject("/api/v1/open_api/sub_store?user=sub&pwd=Passw0rd!", String.class);
        assertTrue(r.contains("upload="), r);
        String bad = rest.getForObject("/api/v1/open_api/sub_store?user=sub&pwd=nope", String.class);
        assertFalse(bad.contains("upload="), bad);
    }
}
