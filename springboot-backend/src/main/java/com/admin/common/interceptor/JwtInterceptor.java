package com.admin.common.interceptor;


import com.admin.common.exception.UnauthorizedException;
import com.admin.common.utils.JwtUtil;
import com.admin.common.utils.TokenAuthChecker;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.HandlerInterceptor;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;


/**
 * JWT拦截器，验证用户是否登录
 */
public class JwtInterceptor implements HandlerInterceptor {
    public static final String USER_ID = JwtInterceptor.class.getName() + ".userId";

    @Resource
    private TokenAuthChecker tokenAuthChecker;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String token = request.getHeader("Authorization");

        if (!StringUtils.hasText(token)) {
            throw new UnauthorizedException("未登录或token已过期");
        }


        // 除签名和有效期外，还核对用户当前状态、角色和密码是否变更
        if (!tokenAuthChecker.isActive(token)) {
            throw new UnauthorizedException("无效的token或token已过期");
        }
        request.setAttribute(USER_ID, JwtUtil.getUserIdFromToken(token));
        return true;
    }
} 