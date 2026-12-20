package com.admin.service;

import com.admin.common.lang.R;
import com.admin.common.utils.JwtUtil;
import com.admin.common.utils.PasswordUtil;
import com.admin.entity.User;
import com.admin.mapper.UserMapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

@Service
public class SubscriptionKeys {
    private static final Pattern BEARER = Pattern.compile("Bearer (sub_([1-9][0-9]{0,9})\\.[a-zA-Z0-9_-]{43})");
    private final SecureRandom random = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final UserMapper users;
    private final Instant cutoff;

    public SubscriptionKeys(JdbcTemplate jdbc, UserMapper users, @Value("${subscription.legacy-until:}") String until) {
        this.jdbc = jdbc;
        this.users = users;
        cutoff = until.isBlank() ? Instant.EPOCH : Instant.parse(until);
        if (cutoff.isAfter(Instant.now().plus(30, ChronoUnit.DAYS))) {
            throw new IllegalArgumentException("旧订阅截止时间超过 30 天");
        }
    }

    private record Key(long revision, byte[] digest, String passwordVersion) {
        boolean valid(User owner) {
            return digest != null && JwtUtil.passwordVersion(owner.getPwd()).equals(passwordVersion);
        }
    }

    private Key key(long id) {
        var rows = jdbc.query("SELECT revision,digest,password_version FROM subscription_key WHERE user_id=?",
                (rs, row) -> new Key(rs.getLong(1), rs.getBytes(2), rs.getString(3)), id);
        return rows.isEmpty() ? new Key(0, null, null) : rows.get(0);
    }

    private static boolean active(User user) {
        return user != null && user.getStatus() == 1
                && (user.getRoleId() == 0 || user.getExpTime() > System.currentTimeMillis());
    }

    private static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public User authorize(String header, String name, String pwd) {
        if (header == null) {
            if (!Instant.now().isBefore(cutoff) || name == null || name.isBlank() || name.length() > 100
                    || pwd == null || pwd.isEmpty() || pwd.length() > 1024) {
                return null;
            }
            User user = users.selectOne(new QueryWrapper<User>().eq("user", name).last("LIMIT 1"));
            return active(user) && key(user.getId()).revision() == 0 && PasswordUtil.matches(pwd, user.getPwd()) ? user : null;
        }
        var matcher = BEARER.matcher(header);
        if (name != null || pwd != null || !matcher.matches()) {
            return null;
        }
        long id = Long.parseLong(matcher.group(2));
        User owner = users.selectById(id);
        if (!active(owner)) {
            return null;
        }
        Key key = key(id);
        return key.valid(owner) && MessageDigest.isEqual(key.digest(), digest(matcher.group(1))) ? owner : null;
    }

    @Transactional(timeout = 8)
    public R manage(String jwt, String action, Long revision) {
        long id = JwtUtil.getUserIdFromToken(jwt);
        User user = users.selectOne(new QueryWrapper<User>().eq("id", id).last("FOR UPDATE"));
        if (!active(user) || !Objects.equals(JwtUtil.getPayload(jwt).get("pv"), JwtUtil.passwordVersion(user.getPwd()))) {
            return R.err(401, "登录已失效");
        }
        Key key = key(id);
        if ("status".equals(action)) {
            return R.ok(Map.of("active", key.valid(user), "revision", key.revision()));
        }
        if (revision == null || revision != key.revision()) {
            return R.err(409, "订阅凭据已变更，请重新打开");
        }
        if ("revoke".equals(action) && key.valid(user)) {
            jdbc.update("UPDATE subscription_key SET digest=NULL,password_version=NULL,revision=revision+1 WHERE user_id=?", id);
            return R.ok(Map.of("active", false, "revision", revision + 1));
        }
        if (!"issue".equals(action) || key.valid(user)) {
            return R.err("无法执行该操作，请核对订阅状态");
        }

        byte[] nonce = new byte[32];
        random.nextBytes(nonce);
        String token = "sub_" + id + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
        String version = JwtUtil.passwordVersion(user.getPwd());
        if (revision == 0) {
            jdbc.update("INSERT INTO subscription_key(user_id,revision,digest,password_version) VALUES (?,1,?,?)",
                    id, digest(token), version);
        } else {
            jdbc.update("UPDATE subscription_key SET revision=revision+1,digest=?,password_version=? WHERE user_id=?",
                    digest(token), version, id);
        }
        return R.ok(Map.of("token", token, "active", true, "revision", revision + 1));
    }
}
