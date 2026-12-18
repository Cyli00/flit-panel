package com.admin.common.aop;

import com.admin.common.lang.R;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;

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

    @Test
    void responseLogKeepsOnlyCodeMsgAndDataShape() {
        String cmd = "curl -L https://example.test/install.sh -o ./install.sh && ./install.sh -a 1.2.3.4:6365 -s node-secret-xyz";
        String out = LogAspect.summarizeResponse(R.ok(cmd));
        assertFalse(out.contains("node-secret-xyz"), out);
        assertTrue(out.contains("code:0"), out);
        assertTrue(out.contains("<String len=" + cmd.length() + ">"), out);

        HashMap<String, Object> login = new HashMap<>();
        login.put("token", "eyJ.abc.def");
        assertFalse(LogAspect.summarizeResponse(R.ok(login)).contains("eyJ"));
        assertTrue(LogAspect.summarizeResponse(R.ok(Arrays.asList(1, 2, 3))).contains("size=3"));
        assertTrue(LogAspect.summarizeResponse(R.err("端口转发不存在")).contains("端口转发不存在"));
        assertEquals("无返回值", LogAspect.summarizeResponse(null));
    }
}
