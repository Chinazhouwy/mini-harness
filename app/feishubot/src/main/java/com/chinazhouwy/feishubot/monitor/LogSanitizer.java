package com.chinazhouwy.feishubot.monitor;

import java.util.regex.Pattern;

/**
 * 日志与事件摘要脱敏工具：防止私聊原文、飞书 ID 或凭据 Token 在 INFO 日志中明文刷屏。
 */
public final class LogSanitizer {
    private static final Pattern SECRET_PATTERN =
            Pattern.compile("(?i)(bearer\\s+|oc_sk_|sk-|cli_|api[_-]?key\\s*[=:]\\s*|secret\\s*[=:]\\s*)([A-Za-z0-9._\\-]{6,})");

    private LogSanitizer() {}

    /** 掩码标识（如 appId / openId / chatId）：保留前 6 位与后 2 位。 */
    public static String maskId(String id) {
        if (id == null || id.isBlank()) return "-";
        if (id.length() <= 8) return id.substring(0, Math.min(2, id.length())) + "***";
        return id.substring(0, 6) + "***" + id.substring(id.length() - 2);
    }

    /** 生成单行脱敏预览：转义控制字符、屏蔽疑似密钥、按长度截断。 */
    public static String preview(String value, int maxChars) {
        if (value == null) return "null";
        String masked = redactSecrets(value);
        int limit = Math.max(8, maxChars);
        StringBuilder out = new StringBuilder(Math.min(masked.length(), limit) + 6);
        int len = Math.min(masked.length(), limit);
        for (int i = 0; i < len; i++) {
            char ch = masked.charAt(i);
            switch (ch) {
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(ch);
            }
        }
        if (masked.length() > limit) {
            out.append("...(").append(masked.length()).append(" chars)");
        }
        return out.toString();
    }

    /** 脱敏可能混入正文或异常信息中的 Bearer / sk- / cli_ 等凭据。 */
    public static String redactSecrets(String value) {
        if (value == null || value.isEmpty()) return "";
        return SECRET_PATTERN.matcher(value).replaceAll("$1***");
    }
}
