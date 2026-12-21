package com.admin.service;

import com.admin.common.exception.RequestRejectedException;
import org.springframework.util.DigestUtils;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.StringJoiner;
import java.util.regex.Pattern;

public record PaddingScheme(String text, String md5, boolean warning) {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern KEY = Pattern.compile("0|[1-9][0-9]?");
    private static final Pattern RANGE = Pattern.compile("([1-9][0-9]{0,4})-([1-9][0-9]{0,4})");

    private static void require(boolean valid) {
        if (!valid) throw new RequestRejectedException("Padding 格式错误，请检查 stop、序号、范围和分隔符");
    }

    public static PaddingScheme parse(String text) {
        require(text != null && !text.isEmpty() && text.length() <= 65535 && text.indexOf('\r') < 0);
        var keys = new HashSet<String>();
        int stop = 0;
        boolean warning = false;
        String body = text.endsWith("\n") ? text.substring(0, text.length() - 1) : text;
        for (String line : body.split("\n", -1)) {
            int split = line.indexOf('=');
            require(split > 0);
            String key = line.substring(0, split);
            String rule = line.substring(split + 1);
            require(keys.add(key));
            if ("stop".equals(key)) {
                require(KEY.matcher(rule).matches());
                stop = Integer.parseInt(rule);
                require(stop >= 1 && stop <= 32);
                continue;
            }
            require(KEY.matcher(key).matches());
            String[] parts = rule.split(",", -1);
            require(parts.length <= 128 && (!"0".equals(key) || parts.length == 1));
            int sum = 0;
            for (int i = 0; i < parts.length; i++) {
                if ("c".equals(parts[i])) {
                    require(i > 0 && i < parts.length - 1 && !"c".equals(parts[i-1]));
                    continue;
                }
                var bounds = RANGE.matcher(parts[i]);
                require(bounds.matches());
                int lo = Integer.parseInt(bounds.group(1));
                int hi = Integer.parseInt(bounds.group(2));
                sum += hi;
                require(lo <= hi && hi <= 16384 && sum <= 65535);
                warning |= hi > 1400 || lo == hi;
            }
        }
        require(keys.remove("stop") && keys.contains("0"));
        for (String key : keys) require(Integer.parseInt(key) < stop);
        return new PaddingScheme(text, DigestUtils.md5DigestAsHex(text.getBytes(StandardCharsets.US_ASCII)), warning);
    }

    public static PaddingScheme generate() {
        int stop = RANDOM.nextInt(6, 11);
        var lines = new StringJoiner("\n").add("stop=" + stop).add("0=80-320").add("1=160-480");
        int count = RANDOM.nextInt(4, 7);
        var pieces = new StringJoiner(",c,");
        for (int i = 0; i < count; i++) {
            int lo = RANDOM.nextInt((2000 + count - 1) / count, 750);
            pieces.add(lo + "-" + RANDOM.nextInt(lo + 100, 1401));
        }
        lines.add("2=" + pieces);
        for (int i = 3; i < stop; i++) {
            String prefix = RANDOM.nextInt(10) < 3 ? "60-180," : "";
            lines.add(i + "=" + prefix + RANDOM.nextInt(300, 701) + "-" + RANDOM.nextInt(800, 1401));
        }
        return parse(lines.toString());
    }
}
