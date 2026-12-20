package com.admin.common.utils;

import com.admin.entity.User;
import com.admin.mapper.UserMapper;
import org.springframework.stereotype.Component;

import jakarta.annotation.Resource;
import java.util.Map;
import java.util.Objects;

/**
 * 在签名和有效期之外，再按数据库里的用户当前状态校验 token：
 * 用户被删除、被停用（status=0）、角色被改动、或密码已修改时，旧 token 立即失效。
 */
@Component
public class TokenAuthChecker {

    private static final int USER_STATUS_DISABLED = 0;

    @Resource
    private UserMapper userMapper;

    public boolean isActive(String token) {
        if (!JwtUtil.validateToken(token)) {
            return false;
        }
        try {
            Map<String, Object> payload = JwtUtil.getPayload(token);
            Object sub = payload.get("sub");
            if (sub == null) {
                return false;
            }
            User user = userMapper.selectById(Long.parseLong(sub.toString()));
            if (user == null || Objects.equals(user.getStatus(), USER_STATUS_DISABLED)) {
                return false;
            }
            Object roleId = payload.get("role_id");
            if (roleId == null || !Objects.equals(user.getRoleId(), Integer.parseInt(roleId.toString()))) {
                return false;
            }
            Object pv = payload.get("pv");
            return pv != null && Objects.equals(pv.toString(), JwtUtil.passwordVersion(user.getPwd()));
        } catch (Exception e) {
            return false;
        }
    }
}
