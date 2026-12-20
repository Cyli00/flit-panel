package com.admin.common.utils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCrypt;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

class PasswordUtilTest {

    @AfterEach
    void restoreMode() {
        PasswordUtil.setStrongHashEnabled(true);
    }

    @Test
    void bcryptRoundTrip() {
        String h = PasswordUtil.hash("s3cret!");
        assertTrue(h.startsWith(PasswordUtil.PREFIX));
        assertTrue(h.length() <= 100, "pwd 字段是 varchar(100)");
        assertNotEquals(h, PasswordUtil.hash("s3cret!"), "同一密码两次哈希应带不同盐");
        assertTrue(PasswordUtil.matches("s3cret!", h));
        assertFalse(PasswordUtil.matches("S3cret!", h));
        assertFalse(PasswordUtil.needsUpgrade(h));
    }

    @Test
    void everyByteCountsEvenPast72Bytes() {
        String base = String.join("", Collections.nCopies(10, "abcdefgh")); // 80 字节
        String h = PasswordUtil.hash(base + "A");
        assertTrue(PasswordUtil.matches(base + "A", h));
        assertFalse(PasswordUtil.matches(base + "B", h), "第 72 字节之后不同也必须校验失败");
        assertFalse(PasswordUtil.matches(base, h));

        // 多字节字符：24 个汉字正好 72 字节，之后再加内容
        String cjk = String.join("", Collections.nCopies(24, "密")) ;
        String hc = PasswordUtil.hash(cjk + "尾巴一");
        assertFalse(PasswordUtil.matches(cjk + "尾巴二", hc));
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
    void plainBcryptFromEarlierBuildsRejectsLongInputsAndIsUpgraded() {
        for (String boundary : new String[]{"abcdefgh".repeat(9), "密".repeat(24)}) {
            String plain = BCrypt.hashpw(boundary, BCrypt.gensalt(4));
            assertTrue(PasswordUtil.matches(boundary, plain));
            assertFalse(PasswordUtil.matches(boundary + "x", plain));
            assertFalse(PasswordUtil.matches(boundary + "密", plain));
        }
        String shortPlain = BCrypt.hashpw("short-pass", BCrypt.gensalt(4));
        assertTrue(PasswordUtil.matches("short-pass", shortPlain));
        assertTrue(PasswordUtil.needsUpgrade(shortPlain));
    }

    @Test
    void compatModeKeepsMd5SoRollbackStaysPossible() {
        PasswordUtil.setStrongHashEnabled(false);
        String h = PasswordUtil.hash("admin_user");
        assertEquals("3c85cdebade1c51cf64ca9f3c09d182d", h);
        assertFalse(PasswordUtil.needsUpgrade(h), "兼容模式下登录不迁移");
        // 已经迁移过的强哈希在兼容模式下照样能校验
        PasswordUtil.setStrongHashEnabled(true);
        String strong = PasswordUtil.hash("x-pass");
        PasswordUtil.setStrongHashEnabled(false);
        assertTrue(PasswordUtil.matches("x-pass", strong));
    }

    @Test
    void rejectsEmpty() {
        assertFalse(PasswordUtil.matches("", PasswordUtil.hash("x")));
        assertFalse(PasswordUtil.matches("x", null));
        assertThrows(IllegalArgumentException.class, () -> PasswordUtil.hash(""));
    }
}
