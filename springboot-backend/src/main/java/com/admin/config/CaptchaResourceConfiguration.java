package com.admin.config;

import cloud.tianai.captcha.common.constant.CaptchaTypeConstant;
import cloud.tianai.captcha.resource.CrudResourceStore;
import cloud.tianai.captcha.resource.FontCache;
import cloud.tianai.captcha.resource.ResourceStore;
import cloud.tianai.captcha.resource.common.model.dto.Resource;
import cloud.tianai.captcha.resource.common.model.dto.ResourceMap;
import cloud.tianai.captcha.resource.impl.provider.ClassPathResourceProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

@Component
@RequiredArgsConstructor
public class CaptchaResourceConfiguration {

    private final ResourceStore resourceStore;


    private static final String[] OPTIONS = {
            "SLIDER", "WORD_IMAGE_CLICK", "ROTATE", "CONCAT"
    };

    @PostConstruct
    public void init() {
        if (!(resourceStore.getTarget() instanceof CrudResourceStore resources)) {
            throw new IllegalStateException("验证码存储不支持加载本地图片");
        }
        for (int i = 1; i <= 10; i++) {
            ResourceMap template = new ResourceMap("default", 4);
            template.put("active.png", new Resource(ClassPathResourceProvider.NAME, "slide/" + i + "/1.png"));
            template.put("fixed.png", new Resource(ClassPathResourceProvider.NAME, "slide/" + i + "/2.png"));
            resources.addTemplate(CaptchaTypeConstant.SLIDER, template);
        }


        // 添加自定义背景图片
        for (String option : OPTIONS) {
            for (int i = 1; i <= 26; i++) {
                resources.addResource(option, new Resource("classpath", "bgimages/" + i + ".jpg", "default"));
            }
        }


        //添加自定义字体
        resources.addResource(FontCache.FONT_TYPE, new Resource("classpath", "fonts/SIMSUN.TTC", "default"));
    }
}