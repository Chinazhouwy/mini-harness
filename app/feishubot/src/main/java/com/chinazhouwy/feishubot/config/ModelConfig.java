package com.chinazhouwy.feishubot.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * 统一模型配置：支持 OpenCode Go（ARENA_LLM_* 环境变量或 llm.env 凭据文件）、通用环境变量与本地 properties 文件。
 * 显式指定的 OpenCode Go 配置不完整或不匹配时立即失败，绝不静默回退到其他付费接口。
 */
public record ModelConfig(
        String provider,
        String apiKey,
        String baseUrl,
        String model
) {
    public static final String OPENCODE_GO_PROVIDER = "opencode_go";
    public static final String OPENCODE_GO_BASE = "https://opencode.ai/zen/go/v1";
    public static final String OPENCODE_GO_MODEL = "deepseek-v4.1-flash-fast";

    public ModelConfig(String apiKey, String baseUrl, String model) {
        this(inferProvider(baseUrl), apiKey, baseUrl, model);
    }

    public ModelConfig {
        provider = trimToNull(provider) == null ? inferProvider(baseUrl) : provider.trim();
        requireNonBlank(apiKey, "apiKey");
        requireNonBlank(baseUrl, "baseUrl");
        requireNonBlank(model, "model");
    }

    public boolean isOpenCodeGo() {
        return OPENCODE_GO_PROVIDER.equalsIgnoreCase(provider)
                || OPENCODE_GO_BASE.equalsIgnoreCase(baseUrl.replaceAll("/+$", ""));
    }

    /** 脱敏摘要，用于启动日志核验，绝不包含 API Key。 */
    public String safeSummary() {
        return "provider=" + provider + " baseUrl=" + baseUrl + " model=" + model;
    }

    /** 严格读取 R-004 量化研究要求的 OpenCode Go 配置，配置不符时立即抛异常。 */
    public static ModelConfig quantResearch() {
        return validateOpenCodeGo(
                trimToNull(System.getenv("ARENA_LLM_PROVIDER")),
                trimToNull(System.getenv("ARENA_LLM_API_KEY")),
                trimToNull(System.getenv("ARENA_LLM_API_BASE")),
                trimToNull(System.getenv("ARENA_LLM_MODEL"))
        );
    }

    /** 按明确优先级加载主助手模型配置：ARENA_LLM_* > MINIHARNESS_* 环境变量 > 指定配置文件（支持 llm.env 与 properties）> 本地默认文件。 */
    public static ModelConfig load() throws IOException {
        if (trimToNull(System.getenv("ARENA_LLM_PROVIDER")) != null
                || trimToNull(System.getenv("ARENA_LLM_API_KEY")) != null) {
            return quantResearch();
        }
        String envKey = trimToNull(System.getenv("MINIHARNESS_API_KEY"));
        String envBase = trimToNull(System.getenv("MINIHARNESS_BASE_URL"));
        String envModel = trimToNull(System.getenv("MINIHARNESS_MODEL"));
        if (envKey != null || envBase != null || envModel != null) {
            if (envKey == null || envBase == null || envModel == null) {
                throw new IOException("环境变量 MINIHARNESS_API_KEY / MINIHARNESS_BASE_URL / MINIHARNESS_MODEL 必须同时设置");
            }
            return new ModelConfig(envKey, envBase, envModel);
        }
        return loadProperties();
    }

    public static ModelConfig loadProperties() throws IOException {
        Properties props = new Properties();
        String configuredPath = trimToNull(System.getProperty("miniharness.config"));
        if (configuredPath == null) {
            configuredPath = trimToNull(System.getenv("MINIHARNESS_CONFIG"));
        }
        if (configuredPath != null) {
            try (InputStream in = Files.newInputStream(Path.of(configuredPath))) {
                props.load(in);
            }
        } else {
            Path config = findProjectFile("config/openrouter.local.properties");
            try (InputStream in = config != null ? Files.newInputStream(config)
                    : ModelConfig.class.getClassLoader().getResourceAsStream("openrouter.local.properties")) {
                if (in == null) {
                    throw new IOException("找不到 config/openrouter.local.properties；也可设置 ARENA_LLM_*、MINIHARNESS_* 或 MINIHARNESS_CONFIG");
                }
                props.load(in);
            }
        }
        return fromProperties(props);
    }

    /** 解析 Properties 或 .env 风格键值对；检测到 ARENA_LLM_* 字段时按 OpenCode Go 严格校验。 */
    public static ModelConfig fromProperties(Properties props) {
        String arenaProvider = stripQuotes(props.getProperty("ARENA_LLM_PROVIDER"));
        String arenaKey = stripQuotes(props.getProperty("ARENA_LLM_API_KEY"));
        String arenaBase = stripQuotes(props.getProperty("ARENA_LLM_API_BASE"));
        String arenaModel = stripQuotes(props.getProperty("ARENA_LLM_MODEL"));
        if (arenaProvider != null || arenaKey != null || arenaBase != null || arenaModel != null) {
            return validateOpenCodeGo(arenaProvider, arenaKey, arenaBase, arenaModel);
        }
        return new ModelConfig(
                firstNonBlank(stripQuotes(props.getProperty("miniharness.api.key")), stripQuotes(props.getProperty("openrouter.api.key"))),
                firstNonBlank(stripQuotes(props.getProperty("miniharness.base.url")), stripQuotes(props.getProperty("openrouter.base.url"))),
                firstNonBlank(stripQuotes(props.getProperty("miniharness.model")), stripQuotes(props.getProperty("openrouter.model")))
        );
    }

    private static ModelConfig validateOpenCodeGo(String provider, String key, String base, String model) {
        String normalizedBase = base == null ? null : base.replaceAll("/+$", "");
        if (!OPENCODE_GO_PROVIDER.equals(provider)
                || !OPENCODE_GO_BASE.equals(normalizedBase)
                || !OPENCODE_GO_MODEL.equals(model)
                || key == null) {
            throw new IllegalStateException("OpenCode Go configuration mismatch: expected provider="
                    + OPENCODE_GO_PROVIDER + ", base=" + OPENCODE_GO_BASE + ", model=" + OPENCODE_GO_MODEL);
        }
        return new ModelConfig(OPENCODE_GO_PROVIDER, key, normalizedBase, model);
    }

    private static String inferProvider(String baseUrl) {
        if (baseUrl == null) return "unknown";
        String normalized = baseUrl.trim().replaceAll("/+$", "");
        if (OPENCODE_GO_BASE.equalsIgnoreCase(normalized)) return OPENCODE_GO_PROVIDER;
        if (normalized.contains("deepseek.com")) return "deepseek";
        if (normalized.contains("openrouter.ai")) return "openrouter";
        return "openai_compatible";
    }

    private static Path findProjectFile(String relativePath) {
        for (Path directory = Path.of("").toAbsolutePath().normalize(); directory != null;
             directory = directory.getParent()) {
            Path candidate = directory.resolve(relativePath);
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static String stripQuotes(String value) {
        String trimmed = trimToNull(value);
        if (trimmed == null) return null;
        if (trimmed.length() >= 2 && ((trimmed.startsWith("\"") && trimmed.endsWith("\""))
                || (trimmed.startsWith("'") && trimmed.endsWith("'")))) {
            return trimToNull(trimmed.substring(1, trimmed.length() - 1));
        }
        return trimmed;
    }

    private static String firstNonBlank(String a, String b) {
        String first = trimToNull(a);
        return first != null ? first : trimToNull(b);
    }

    private static String trimToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少模型配置字段: " + name);
        }
    }
}
