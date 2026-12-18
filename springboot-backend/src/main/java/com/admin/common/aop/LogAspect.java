package com.admin.common.aop;

import com.admin.common.interceptor.JwtInterceptor;
import com.admin.common.lang.R;
import com.admin.common.utils.HttpContextUtils;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;

@Component
@Aspect
@Slf4j
public class LogAspect {

    @Around("@annotation(com.admin.common.aop.LogAnnotation)")
    public Object audit(ProceedingJoinPoint call) throws Throwable {
        var request = HttpContextUtils.getHttpServletRequest();
        Object actor = request.getAttribute(JwtInterceptor.USER_ID);
        String operation = call.getSignature().toShortString();
        String address = request.getRemoteAddr();
        try {
            Object value = call.proceed();
            log.info("操作 {}，用户 {}，来源 {}，结果 {}", operation, actor, address, summarizeResponse(value));
            return value;
        } catch (Throwable e) {
            log.warn("操作 {}，用户 {}，来源 {}，异常类型 {}", operation, actor, address, e.getClass().getName());
            throw e;
        }
    }

    static String summarizeResponse(Object response) {
        if (response instanceof R result) {
            return "{code:" + result.getCode() + ", data:" + describe(result.getData()) + "}";
        }
        return describe(response);
    }

    private static String describe(Object data) {
        if (data == null) return "null";
        if (data instanceof CharSequence text) return "<String len=" + text.length() + ">";
        if (data instanceof Collection<?> list) return "<Collection size=" + list.size() + ">";
        if (data instanceof Map<?, ?> map) return "<Map size=" + map.size() + ">";
        return data.getClass().getSimpleName();
    }
}
