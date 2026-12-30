package com.chinazhouwy.feishubot.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * 统一模型配置：支持 OpenCode Go（ARENA_LLM_*）、通用环境变量（MINIHARNESS_*）与本地 properties 文件。
 * 显式指定的配置不完整或不匹配时立即失败，绝不静默切换其他模型。
 */
public record ModelConfig(
        String apiKey,
        String baseUrl,
        String model
) {
    public static final String OPENCODE_GO_BASE = "https://opencode.ai/zen/go/v1";
    public static final String OPENCODE_GO_MODEL = "deepseek-v4.1-flash-fast";

    public ModelConfig {
        requireNonBlank(apiKey, "apiKey");
        requireNonBlank(baseUrl, "baseUrl");
        requireNonBlank(model, "model");
    }

    /** 严格读取 R-004 量化研究要求的 OpenCode Go 配置，配置不符时立即抛异常。 */
    public static ModelConfig quantResearch() {
        String provider = trimToNull(System.getenv("ARENA_LLM_PROVIDER"));
        String key = trimToNull(System.getenv("ARENA_LLM_API_KEY"));
        String base = trimToNull(System.getenv("ARENA_LLM_API_BASE"));
        String model = trimToNull(System.getenv("ARENA_LLM_MODEL"));
        if (!"opencode_go".equals(provider)
                || !OPENCODE_GO_BASE.equals(base)
                || !OPENCODE_GO_MODEL.equals(model)
                || key == null) {
            throw new IllegalStateException("OpenCode Go configuration mismatch");
        }
        return new ModelConfig(key, base, model);
    }

    /** 按明确优先级加载主助手模型配置：ARENA_LLM_* > MINIHARNESS_* 环境变量 > 指定配置文件 > 本地默认文件。 */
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
        return new ModelConfig(
                firstNonBlank(props.getProperty("miniharness.api.key"), props.getProperty("openrouter.api.key")),
                firstNonBlank(props.getProperty("miniharness.base.url"), props.getProperty("openrouter.base.url")),
                firstNonBlank(props.getProperty("miniharness.model"), props.getProperty("openrouter.model"))
        );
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
