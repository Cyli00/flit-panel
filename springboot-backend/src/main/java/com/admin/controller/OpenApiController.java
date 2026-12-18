package com.admin.controller;

import com.admin.common.lang.R;
import com.admin.entity.User;
import com.admin.entity.UserTunnel;
import com.admin.mapper.UserTunnelMapper;
import com.admin.service.SubscriptionKeys;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.*;

import jakarta.servlet.http.HttpServletResponse;
import java.math.BigInteger;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1")
public class OpenApiController {
    private final SubscriptionKeys keys;
    private final UserTunnelMapper grants;

    public record Action(String action, Long revision) {}

    @PostMapping("/user/subscription")
    public R manage(@RequestHeader(HttpHeaders.AUTHORIZATION) String token, @RequestBody Action request,
                    HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return keys.manage(token, request.action(), request.revision());
    }

    @GetMapping("/open_api/sub_store")
    public Object subscription(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String header,
                               @RequestParam(value = "user", required = false) String user,
                               @RequestParam(value = "pwd", required = false) String pwd,
                               @RequestParam(value = "tunnel", defaultValue = "-1") String tunnel,
                               HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        User owner = keys.authorize(header, user, pwd);
        if (owner == null) {
            response.setStatus(401);
            return R.err(401, "订阅凭据无效");
        }

        String value;
        if ("-1".equals(tunnel)) {
            value = usage(owner.getInFlow(), owner.getOutFlow(), owner.getFlow(), owner.getExpTime());
        } else {
            UserTunnel grant = tunnel.matches("[1-9][0-9]{0,9}") ? grants.selectOne(new QueryWrapper<UserTunnel>()
                    .eq("id", tunnel).eq("user_id", owner.getId()).eq("status", 1)
                    .gt("exp_time", System.currentTimeMillis())) : null;
            if (grant == null) {
                response.setStatus(404);
                return R.err(404, "隧道不存在");
            }
            value = usage(grant.getInFlow(), grant.getOutFlow(), grant.getFlow(), grant.getExpTime());
        }
        response.setHeader("subscription-userinfo", value);
        return value;
    }

    private String usage(long input, long output, long gb, long expiry) {
        return "upload=" + input + "; download=" + output + "; total=" + BigInteger.valueOf(gb).shiftLeft(30)
                + "; expire=" + expiry / 1000;
    }
}
