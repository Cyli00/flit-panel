package com.admin.common.aop;

import com.admin.common.lang.R;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LogAspectMaskTest {

    @Test
    void excludesUntrustedErrorMessagesFromAudit() {
        String message = "数据库异常\n登录凭据 sensitive";
        assertEquals("{code:-1, data:null}", LogAspect.summarizeResponse(R.err(message)));
    }

    @Test
    void excludesCredentialsEvenWithoutKnownFieldNames() {
        var value = Map.of("renamed", List.of("sensitive"), "password", "sensitive");
        String result = LogAspect.summarizeResponse(R.ok(value));
        assertTrue(result.contains("size=2"));
        assertFalse(result.contains("sensitive"));
        assertFalse(result.contains("renamed"));
    }

    @Test
    void summarizesInstallationCommandWithoutItsBody() {
        String command = "printf '%s' 'invitation' | bash install.sh --enroll";
        String result = LogAspect.summarizeResponse(R.ok(command));
        assertTrue(result.contains("code:0"));
        assertTrue(result.contains("len=" + command.length()));
        assertFalse(result.contains("invitation"));
    }
}
