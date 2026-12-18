package com.admin.common.aop;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LogAspectMaskTest {

    @Test
    void masksPasswordsTokensAndSecrets() {
        String in = "{\"username\":\"admin_user\",\"password\":\"p@ss\\\"word\",\"captchaId\":\"c1\"}";
        String out = LogAspect.maskSensitive(in);
        assertFalse(out.contains("p@ss"), out);
        assertTrue(out.contains("\"username\":\"admin_user\""), out);
        assertTrue(out.contains("\"captchaId\":\"c1\""), out);

        String change = "{\"currentPassword\":\"a\",\"newPassword\":\"b\",\"confirmPassword\":\"b\",\"newUsername\":\"x\"}";
        assertEquals("{\"currentPassword\":\"***\",\"newPassword\":\"***\",\"confirmPassword\":\"***\",\"newUsername\":\"x\"}",
                LogAspect.maskSensitive(change));

        String resp = "{\"code\":0,\"data\":{\"token\":\"eyJ.abc.def\",\"name\":\"u\"}}";
        assertFalse(LogAspect.maskSensitive(resp).contains("eyJ"));

        String openApi = "{\"tunnel\":\"-1\",\"pwd\":\"plain\",\"user\":\"u\"}";
        assertFalse(LogAspect.maskSensitive(openApi).contains("plain"));

        String node = "{\"secret\":\"node-secret\",\"rawData\":\"{}\"}";
        assertFalse(LogAspect.maskSensitive(node).contains("node-secret"));
    }

    @Test
    void leavesOtherTextAlone() {
        assertNull(LogAspect.maskSensitive(null));
        assertEquals("无参数", LogAspect.maskSensitive("无参数"));
        assertEquals("{\"n\":\"1_2_3\",\"u\":10}", LogAspect.maskSensitive("{\"n\":\"1_2_3\",\"u\":10}"));
    }
}
