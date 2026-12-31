package com.chinazhouwy.feishubot.tool;

import com.chinazhouwy.feishubot.config.ModelConfig;
import com.chinazhouwy.feishubot.monitor.LogSanitizer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * DeepSeek 官方联网工具：web_search / web_fetch 固定访问 api.deepseek.com。
 *
 * <p>严格按供应商隔离凭据：
 * <ul>
 *   <li>仅接受显式配置的 DeepSeek Web API Key（{@code feishu.web.api-key} / {@code DEEPSEEK_WEB_API_KEY}），
 *       或仅在主 {@link ModelConfig} 明确为 {@code deepseek} 且指向 {@code https://api.deepseek.com} 时复用。</li>
 *   <li>绝不复用 OpenCode Go（{@code oc_sk_*}）或其他供应商密钥，避免跨供应商泄露凭据。</li>
 *   <li>禁用 HTTP 自动重定向（{@code Redirect.NEVER}），防止 Authorization 头被跨主机转发。</li>
 * </ul>
 */
@Component
public class DeepSeekWebTools {
    private static final Logger log = LoggerFactory.getLogger(DeepSeekWebTools.class);
    private static final String DEEPSEEK_HOST = "api.deepseek.com";
    private static final String SEARCH_URL = "https://api.deepseek.com/v1/tools/search";
    private static final String FETCH_URL = "https://api.deepseek.com/v1/tools/fetch";

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final String apiKey;

    @Autowired
    public DeepSeekWebTools(
            @Value("${feishu.web.api-key:}") String webApiKey,
            ObjectProvider<ModelConfig> modelConfigProvider) {
        this(resolveIsolatedDeepSeekKey(webApiKey, System.getenv("DEEPSEEK_WEB_API_KEY"),
                modelConfigProvider.getIfAvailable()));
    }

    /** 便于离线测试注入或验证跨供应商凭据隔离，不读取真实配置。 */
    public DeepSeekWebTools(String apiKey) {
        this.apiKey = sanitizeDeepSeekKey(apiKey);
    }

    static String resolveIsolatedDeepSeekKey(String configuredWebKey, String envWebKey, ModelConfig modelConfig) {
        String explicit = firstNonBlank(configuredWebKey, envWebKey);
        if (explicit != null) {
            String safe = sanitizeDeepSeekKey(explicit);
            if (safe.isEmpty()) {
                log.warn("检测到非 DeepSeek 供应商密钥被传入 DeepSeekWebTools，已拒绝并禁用联网工具");
            }
            return safe;
        }
        if (modelConfig == null) {
            return "";
        }
        // 严禁将 OpenCode Go 或其它供应商的密钥复用到 api.deepseek.com。
        if (!"deepseek".equalsIgnoreCase(modelConfig.provider()) || !isDeepSeekOfficialBase(modelConfig.baseUrl())) {
            log.info("主模型提供方为 {}，未配置独立 DeepSeek Web API Key，已禁用 DeepSeekWebTools（不跨供应商复用凭据）",
                    modelConfig.provider());
            return "";
        }
        return sanitizeDeepSeekKey(modelConfig.apiKey());
    }

    private static boolean isDeepSeekOfficialBase(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) return false;
        try {
            URI uri = URI.create(baseUrl.trim());
            return "https".equalsIgnoreCase(uri.getScheme()) && DEEPSEEK_HOST.equalsIgnoreCase(uri.getHost());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String sanitizeDeepSeekKey(String key) {
        if (key == null || key.isBlank()) return "";
        String trimmed = key.trim();
        // OpenCode Go 密钥绝不允许发往 DeepSeek 官方接口。
        if (trimmed.startsWith("oc_sk_")) {
            return "";
        }
        return trimmed;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a.trim();
        if (b != null && !b.isBlank()) return b.trim();
        return null;
    }

    /** 仅当存在合法独立的 DeepSeek 官方凭据时启用并允许注册到 Agent 工具箱。 */
    public boolean isEnabled() {
        return apiKey != null && !apiKey.isBlank();
    }

    @Tool(name = "web_search", readOnly = true,
            description = "用 DeepSeek 搜索实时网页，返回标题、链接和摘要；适合查最新资料。")
    public ToolResultBlock webSearch(
            @ToolParam(name = "query", description = "搜索词，最多 128 字符") String query,
            @ToolParam(name = "count", description = "结果条数，1 到 50，默认 5", required = false) Integer count) {
        if (query == null || query.isBlank()) return ToolResultBlock.error("query 不能为空");
        if (!isEnabled()) return ToolResultBlock.error("DeepSeek 联网搜索未启用（未配置独立 DeepSeek Web API Key）");
        int n = count != null && count > 0 ? Math.min(count, 50) : 5;
        String body = "{\"query\":" + quote(query) + ",\"count\":" + n + ",\"need_content\":false}";
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(SEARCH_URL))
                    .timeout(Duration.ofSeconds(30))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) return apiError("web_search", response);

            JsonNode results = mapper.readTree(response.body()).path("results");
            if (!results.isArray() || results.isEmpty()) return ToolResultBlock.success("没有搜到结果。");
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < results.size(); i++) {
                JsonNode item = results.get(i);
                out.append(i + 1).append(". ")
                        .append(item.path("title").asText("")).append('\n')
                        .append("   链接: ").append(item.path("url").asText("")).append('\n')
                        .append("   摘要: ").append(item.path("summary").asText("")).append('\n');
            }
            return ToolResultBlock.success(out.toString().strip());
        } catch (Exception e) {
            log.warn("web_search 失败: {}", LogSanitizer.redactSecrets(e.getMessage()));
            return ToolResultBlock.error("web_search 失败: " + LogSanitizer.redactSecrets(e.getMessage()));
        }
    }

    @Tool(name = "web_fetch", readOnly = true,
            description = "抓取一个 http/https 链接并转成 Markdown 正文，用于阅读网页。")
    public ToolResultBlock webFetch(
            @ToolParam(name = "url", description = "要抓取的 HTTP/HTTPS 链接") String url,
            @ToolParam(name = "max_chars", description = "最多返回多少字符，默认 20000", required = false) Integer maxChars) {
        if (url == null || url.isBlank()) return ToolResultBlock.error("url 不能为空");
        String trimmed = url.strip();
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return ToolResultBlock.error("只支持 http/https 链接");
        }
        if (!isEnabled()) return ToolResultBlock.error("DeepSeek 网页抓取未启用（未配置独立 DeepSeek Web API Key）");
        int limit = maxChars != null && maxChars > 0 ? Math.min(maxChars, 100000) : 20000;
        String body = "{\"url\":" + quote(trimmed) + "}";
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(FETCH_URL))
                    .timeout(Duration.ofSeconds(30))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) return apiError("web_fetch", response);

            JsonNode root = mapper.readTree(response.body());
            String title = root.path("title").asText("");
            String content = root.path("content").asText("");
            if (content.length() > limit) content = content.substring(0, limit) + "\n...[truncated]";
            return ToolResultBlock.success("标题: " + title + "\n\n" + content);
        } catch (Exception e) {
            log.warn("web_fetch 失败: {}", LogSanitizer.redactSecrets(e.getMessage()));
            return ToolResultBlock.error("web_fetch 失败: " + LogSanitizer.redactSecrets(e.getMessage()));
        }
    }

    private ToolResultBlock apiError(String tool, HttpResponse<String> response) {
        log.warn("{} 返回 HTTP {}", tool, response.statusCode());
        String message = LogSanitizer.redactSecrets(response.body());
        if (message != null && message.length() > 300) message = message.substring(0, 300);
        return ToolResultBlock.error(tool + " 返回 HTTP " + response.statusCode() + ": " + message)
                .withState(ToolResultState.ERROR);
    }

    private String quote(String value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalArgumentException("JSON 编码失败", e);
        }
    }
}
