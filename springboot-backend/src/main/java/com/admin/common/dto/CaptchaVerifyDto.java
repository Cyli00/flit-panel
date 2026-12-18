package com.admin.common.dto;

import cloud.tianai.captcha.validator.common.model.dto.ImageCaptchaTrack;
import lombok.Data;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 验证码验证请求DTO
 */
@Data
public class CaptchaVerifyDto {

    @NotBlank
    @Size(max = 128)
    private String id;

    @NotNull
    private ImageCaptchaTrack data;

}
