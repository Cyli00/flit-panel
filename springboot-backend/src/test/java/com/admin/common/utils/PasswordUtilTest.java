package com.admin.common.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PasswordUtilTest {

    @Test
    void bcryptRoundTrip() {
        String h = PasswordUtil.hash("s3cret!");
        assertTrue(h.startsWith("$2"));
        assertNotEquals(h, PasswordUtil.hash("s3cret!"), "同一密码两次哈希应带不同盐");
        assertTrue(PasswordUtil.matches("s3cret!", h));
        assertFalse(PasswordUtil.matches("S3cret!", h));
        assertFalse(PasswordUtil.needsUpgrade(h));
    }

    @Test
    void legacyMd5StillVerifiesAndIsFlaggedForUpgrade() {
        String legacy = Md5Util.md5("admin_user");
        assertEquals("3c85cdebade1c51cf64ca9f3c09d182d", legacy); // gost.sql 里默认管理员的哈希
        assertTrue(PasswordUtil.matches("admin_user", legacy));
        assertFalse(PasswordUtil.matches("other", legacy));
        assertTrue(PasswordUtil.needsUpgrade(legacy));
    }

    @Test
    void rejectsEmpty() {
        assertFalse(PasswordUtil.matches("", PasswordUtil.hash("x")));
        assertFalse(PasswordUtil.matches("x", null));
        assertThrows(IllegalArgumentException.class, () -> PasswordUtil.hash(""));
    }
}
