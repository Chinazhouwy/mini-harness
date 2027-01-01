package com.chinazhouwy.feishubot.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.Map;
import java.util.HashMap;
import java.util.Locale;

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

    public enum Task { CHAT, SCHEDULED, SUBAGENT, MEMORY, QUANT }

    /** The suffix is local configuration only. Never pass it as the provider model ID. */
    public record Target(String id, String effort) {
        public static Target parse(String spec) {
            String[] parts = spec.split("#", 2);
            if (!parts[0].matches("[A-Za-z0-9._-]{1,80}")) {
                throw new IllegalArgumentException("无效 Go 模型 ID");
            }
            if (parts.length == 1) return new Target(parts[0], null);
            String allowed = switch (parts[0]) {
                case "minimax-m4" -> "low|medium|high|xhigh|max";
                case "deepseek-v4-pro" -> "high|max";
                case "glm-5.3", "glm-5.4", "deepseek-v4.1-flash", "deepseek-v4.1-flash-fast", "kimi-k3.1-pro" -> "low|high|max";
                case "qwen4-max" -> "low|high|xhigh";
                default -> throw new IllegalArgumentException("未验证此模型的思考档位，请省略 # 后缀");
            };
            if (!parts[1].matches(allowed)) throw new IllegalArgumentException("不支持的思考档位 " + spec);
            return new Target(parts[0], parts[1]);
        }
    }

    public record Route(Target primary, Target backup) {
        public Route(String primary, String backup) {
            this(Target.parse(primary), Target.parse(backup));
        }

        public Route {
            if (primary.id().equals(backup.id())) throw new IllegalArgumentException("主备模型须不同");
        }
    }

    public Route route(Task task) {
        return route(task, System.getenv());
    }

    Route route(Task task, Map<String, String> env) {
        if (!OPENCODE_GO_BASE.equals(baseUrl.replaceAll("/+$", "")) || !isOpenCodeGo()) {
            throw new IllegalArgumentException("仅允许在 OpenCode Go 内切换");
        }
        String prefix = "MINIHARNESS_" + task + "_";
        String flash = model.equals(OPENCODE_GO_MODEL) ? model + "#high" : model;
        String primary = switch (task) {
            case CHAT -> "deepseek-v4.1-flash#high";
            case MEMORY, QUANT -> flash;
            case SCHEDULED, SUBAGENT -> "minimax-m4#high";
        };
        String backup = switch (task) {
            case CHAT, MEMORY, QUANT -> "minimax-m4#high";
            case SCHEDULED -> "deepseek-v4-pro#high";
            case SUBAGENT -> "glm-5.3#high";
        };
        return new Route(env.getOrDefault(prefix + "PRIMARY", primary),
                env.getOrDefault(prefix + "BACKUP", backup));
    }

    public static Map<String, Route> scheduledOverrides(Map<String, String> env) {
        String prefix = "MINIHARNESS_TASK_";
        var routes = new HashMap<String, Route>();
        env.forEach((key, value) -> {
            if (!key.startsWith(prefix)) return;
            String id = key.substring(prefix.length()).toLowerCase(Locale.ROOT).replace('_', '-');
            String[] pair = value.split(",", -1);
            if (!id.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}") || pair.length != 2
                    || routes.putIfAbsent(id, new Route(pair[0].strip(), pair[1].strip())) != null) {
                throw new IllegalArgumentException("定时任务模型配置无效 " + key);
            }
        });
        return Map.copyOf(routes);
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
