package com.admin.controller;


import com.admin.common.annotation.RequireRole;
import com.admin.common.aop.LogAnnotation;
import com.admin.common.lang.R;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * <p>
 *  网站配置控制器
 * </p>
 *
 * @author QAQ
 * @since 2025-07-24
 */
@RestController
@RequestMapping("/api/v1/config")
public class ViteConfigController extends BaseController {

    @LogAnnotation
    @RequireRole
    @PostMapping("/list")
    public R getConfigs() {
        return viteConfigService.getConfigs();
    }

    @LogAnnotation
    @PostMapping("/get")
    public R getConfigByName(@RequestBody Map<String, String> params) {
        if (!"app_name".equals(params.get("name"))) return R.err(403, "该配置不公开");
        return viteConfigService.getConfigByName("app_name");
    }

    /**
     * 批量更新网站配置
     * 需要管理员权限
     */
    @LogAnnotation
    @RequireRole
    @PostMapping("/update")
    public R updateConfigs(@RequestBody Map<String, String> configMap) {
        return viteConfigService.updateConfigs(configMap);
    }

    /**
     * 更新单个配置项
     * 需要管理员权限
     */
    @LogAnnotation
    @RequireRole
    @PostMapping("/update-single")
    public R updateConfig(@RequestBody Map<String, Object> params) {
        String name = params.get("name").toString();
        String value = params.get("value").toString();
        return viteConfigService.updateConfig(name, value);
    }

}
