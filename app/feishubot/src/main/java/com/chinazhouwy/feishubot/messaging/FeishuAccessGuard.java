package com.chinazhouwy.feishubot.messaging;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 飞书访问白名单守卫：优先读取 {@code feishu.allowed-open-ids} 或环境变量 {@code FEISHU_ALLOWED_OPEN_IDS}；
 * 若未显式配置且 {@link AppCredentials#ownerOpenId()} 来自已校验的加密绑定凭据，则自动仅放行本人 {@code open_id}。
 */
@Component
public final class FeishuAccessGuard {
    private final Set<String> allowedOpenIds;

    @Autowired
    public FeishuAccessGuard(
            @Value("${feishu.allowed-open-ids:}") String configured,
            ObjectProvider<AppCredentials> credentialsProvider) {
        this(resolveAllowed(configured, credentialsProvider.getIfAvailable()));
    }

    public FeishuAccessGuard(String configured) {
        this(parse(configured));
    }

    public FeishuAccessGuard(Set<String> allowedOpenIds) {
        this.allowedOpenIds = allowedOpenIds == null ? Set.of() : Set.copyOf(allowedOpenIds);
    }

    public boolean isRestricted() {
        return !allowedOpenIds.isEmpty();
    }

    public boolean isAllowed(String openId) {
        if (allowedOpenIds.isEmpty()) {
            return true;
        }
        return openId != null && allowedOpenIds.contains(openId.trim());
    }

    private static Set<String> resolveAllowed(String configured, AppCredentials credentials) {
        String effective = (configured != null && !configured.isBlank())
                ? configured
                : System.getenv("FEISHU_ALLOWED_OPEN_IDS");
        Set<String> parsed = parse(effective);
        if (!parsed.isEmpty()) {
            return parsed;
        }
        if (credentials != null && credentials.ownerOpenId() != null) {
            return Set.of(credentials.ownerOpenId());
        }
        return Set.of();
    }

    private static Set<String> parse(String raw) {
        if (raw == null || raw.isBlank()) return Set.of();
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }
}
