package com.admin.common.utils;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * 密码哈希工具。
 * <p>
 * 存储格式（pwd 字段）：
 * <ul>
 *   <li>{@code $fp-hs256-bcrypt$<bcrypt>}：当前格式。先对 UTF-8 明文做 HMAC-SHA256，再 Base64（44 字符），
 *   最后 BCrypt。BCrypt 只读前 72 字节，预哈希保证任意长度的密码每个字节都参与校验，
 *   不会出现"改了第 72 字节之后的内容也能登录"的情况。</li>
 *   <li>32 位十六进制：1.4.3 及以前的无盐 MD5，只用于兼容校验，登录成功后改写。</li>
 *   <li>{@code $2a$/$2b$/$2y$} 开头的裸 BCrypt：只可能来自本分支早期的测试数据。
 *   明文超过 72 字节时直接拒绝（不能可靠校验），否则可校验并改写为当前格式。</li>
 * </ul>
 * <p>
 * 兼容模式（{@link #setStrongHashEnabled(boolean)} 为 false，配置项 password-hash-upgrade）：
 * 新密码和改密仍写无盐 MD5，登录不自动迁移，以便部署后还能回滚到 1.4.3。
 */
public final class PasswordUtil {

    static final String PREFIX = "$fp-hs256-bcrypt$";

    /** 固定的 HMAC key：避免外部泄露的裸 SHA-256 库被直接拿来和这里的 BCrypt 输入对撞 */
    private static final byte[] PREHASH_KEY = "flit-panel/password-prehash/v1".getBytes(StandardCharsets.UTF_8);

    private static final int BCRYPT_MAX_BYTES = 72;

    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder(10);

    private static volatile boolean strongHashEnabled = true;

    private PasswordUtil() {
    }

    public static void setStrongHashEnabled(boolean enabled) {
        strongHashEnabled = enabled;
    }

    public static boolean isStrongHashEnabled() {
        return strongHashEnabled;
    }

    public static String hash(String rawPassword) {
        if (rawPassword == null || rawPassword.isEmpty()) {
            throw new IllegalArgumentException("密码不能为空");
        }
        if (!strongHashEnabled) {
            return Md5Util.md5(rawPassword);
        }
        return PREFIX + ENCODER.encode(prehash(rawPassword));
    }

    public static boolean matches(String rawPassword, String storedHash) {
        if (rawPassword == null || rawPassword.isEmpty() || storedHash == null || storedHash.isEmpty()) {
            return false;
        }
        if (storedHash.startsWith(PREFIX)) {
            return ENCODER.matches(prehash(rawPassword), storedHash.substring(PREFIX.length()));
        }
        if (isPlainBcrypt(storedHash)) {
            if (rawPassword.getBytes(StandardCharsets.UTF_8).length > BCRYPT_MAX_BYTES) {
                return false;
            }
            return ENCODER.matches(rawPassword, storedHash);
        }
        // 兼容旧数据：无盐 MD5，常量时间比较
        String legacy = Md5Util.md5(rawPassword);
        return legacy != null && MessageDigest.isEqual(
                legacy.getBytes(StandardCharsets.UTF_8),
                storedHash.toLowerCase().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 登录成功后是否需要把存储值改写为当前格式。兼容模式下不改写。
     */
    public static boolean needsUpgrade(String storedHash) {
        return strongHashEnabled && storedHash != null && !storedHash.startsWith(PREFIX);
    }

    private static boolean isPlainBcrypt(String storedHash) {
        return storedHash.startsWith("$2a$") || storedHash.startsWith("$2b$") || storedHash.startsWith("$2y$");
    }

    static String prehash(String rawPassword) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(PREHASH_KEY, "HmacSHA256"));
            byte[] digest = mac.doFinal(rawPassword.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 不可用", e);
        }
    }
}
