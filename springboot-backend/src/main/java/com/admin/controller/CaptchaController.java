package com.admin.controller;

import cloud.tianai.captcha.application.ImageCaptchaApplication;
import cloud.tianai.captcha.application.vo.ImageCaptchaVO;
import cloud.tianai.captcha.common.response.ApiResponse;
import com.admin.common.dto.CaptchaVerifyDto;
import com.admin.common.lang.R;
import com.admin.entity.ViteConfig;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

@RestController
@RequestMapping("/api/v1/captcha")
@RequiredArgsConstructor
public class CaptchaController extends BaseController {

    public record Challenge(String id, @JsonIgnoreProperties("id") ImageCaptchaVO captcha) {}

    private static final List<String> TYPES = List.of("SLIDER", "WORD_IMAGE_CLICK", "ROTATE", "CONCAT");
    private final ImageCaptchaApplication application;

    @PostMapping("/check")
    public R check() {
        var config = viteConfigService.getOne(new QueryWrapper<ViteConfig>().eq("name", "captcha_enabled"));
        return R.ok(config != null && "true".equals(config.getValue()) ? 1 : 0);
    }

    @PostMapping("/generate")
    public Challenge generate() {
        var config = viteConfigService.getOne(new QueryWrapper<ViteConfig>().eq("name", "captcha_type"));
        String type = config == null ? "RANDOM" : config.getValue();
        if ("RANDOM".equals(type)) {
            type = TYPES.get(ThreadLocalRandom.current().nextInt(TYPES.size()));
        }
        if (!TYPES.contains(type)) throw new IllegalStateException("验证码类型无效");
        var generated = application.generateCaptcha(type);
        var data = generated.getData();
        if (!generated.isSuccess() || data == null || data.getId() == null || data.getId().isBlank()) {
            throw new IllegalStateException("验证码生成失败");
        }
        return new Challenge(data.getId(), data);
    }

    @PostMapping("/verify")
    public ApiResponse<?> verify(@Valid @RequestBody CaptchaVerifyDto request) {
        var result = application.matching(request.getId(), request.getData());
        return result.isSuccess() ? ApiResponse.ofSuccess(Map.of("validToken", request.getId())) : result;
    }
}
