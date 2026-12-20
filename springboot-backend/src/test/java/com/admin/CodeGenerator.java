package com.admin;

import com.admin.controller.BaseController;
import com.admin.entity.BaseEntity;
import com.baomidou.mybatisplus.generator.FastAutoGenerator;
import com.baomidou.mybatisplus.generator.config.OutputFile;
import com.baomidou.mybatisplus.generator.config.rules.NamingStrategy;
import com.baomidou.mybatisplus.generator.engine.FreemarkerTemplateEngine;

import java.nio.file.Path;
import java.util.Map;
import java.util.Scanner;

public final class CodeGenerator {

    public static void main(String[] args) {
        String host = required("DB_HOST");
        String schema = required("DB_NAME");
        if (!host.matches("[a-zA-Z0-9.-]+(:[0-9]{1,5})?") || !schema.matches("[a-zA-Z0-9_]+")) {
            throw new IllegalArgumentException("数据库地址或库名无效");
        }
        String url = "jdbc:mysql://" + host + "/" + schema
                + "?useUnicode=true&sslMode=VERIFY_IDENTITY&trustCertificateKeyStoreUrl=file:/app/db-tls/ca.p12"
                + "&trustCertificateKeyStoreType=PKCS12&trustCertificateKeyStorePassword=changeit"
                + "&fallbackToSystemTrustStore=false&allowPublicKeyRetrieval=false&allowLoadLocalInfile=false"
                + "&connectTimeout=5000&socketTimeout=30000&characterEncoding=utf8&serverTimezone=Asia/Shanghai";
        String[] tables = tables(args);
        Path root = Path.of("src", "main").toAbsolutePath();
        FastAutoGenerator.create(url, required("DB_USER"), required("DB_PASSWORD"))
                .globalConfig(config -> config.author("QAQ").disableOpenDir().outputDir(root.resolve("java").toString()))
                .packageConfig(config -> config.parent("com.admin")
                        .pathInfo(Map.of(OutputFile.xml, root.resolve("resources/mapper").toString())))
                .strategyConfig(strategy -> {
                    strategy.addInclude(tables);
                    strategy.entityBuilder().superClass(BaseEntity.class).enableLombok()
                            .naming(NamingStrategy.underline_to_camel).columnNaming(NamingStrategy.underline_to_camel)
                            .addSuperEntityColumns("id", "created_time", "updated_time", "status");
                    strategy.serviceBuilder().formatServiceFileName("%sService");
                    strategy.controllerBuilder().superClass(BaseController.class).enableRestStyle().enableHyphenStyle();
                })
                .templateEngine(new FreemarkerTemplateEngine())
                .execute();
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少环境变量 " + name);
        return value;
    }

    private static String[] tables(String[] args) {
        String input = String.join(",", args);
        if (args.length == 0) {
            System.out.println("请输入表名，多个表名用英文逗号分隔");
            try (Scanner scanner = new Scanner(System.in)) {
                if (scanner.hasNextLine()) input = scanner.nextLine().trim();
            }
        }
        if (!input.matches("[a-zA-Z0-9_]+(,[a-zA-Z0-9_]+)*")) throw new IllegalArgumentException("表名无效");
        return input.split(",");
    }
}
