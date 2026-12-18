package com.admin.config;

import com.admin.common.utils.PasswordUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

import jakarta.annotation.PostConstruct;

/**
 * 把 password-hash-upgrade 配置同步到 {@link PasswordUtil}。
 */
@Slf4j
@Configuration
public class PasswordHashConfig {

    @Value("${password-hash-upgrade:true}")
    private boolean passwordHashUpgrade;

    @PostConstruct
    public void init() {
        PasswordUtil.setStrongHashEnabled(passwordHashUpgrade);
        if (!passwordHashUpgrade) {
            log.warn("password-hash-upgrade=false：密码仍按旧的无盐 MD5 保存，登录不迁移（兼容回滚模式）");
        }
    }
}
