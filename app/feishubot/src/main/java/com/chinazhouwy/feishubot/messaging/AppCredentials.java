package com.chinazhouwy.feishubot.messaging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Properties;

/**
 * 飞书应用凭证，按明确优先级加载：
 * <ol>
 *   <li>环境变量 {@code FEISHU_APP_ID} + {@code FEISHU_APP_SECRET}</li>
 *   <li>systemd 加密凭据 {@code $CREDENTIALS_DIRECTORY/quant-feishu}（或 {@code -Dfeishu.credential.json} / {@code FEISHU_CREDENTIAL_JSON}），
 *       并强制校验证书绑定哈希 {@code SHA-256(app|chat|owner) == bound}</li>
 *   <li>本地属性文件 {@code -Dfeishu.config} / {@code FEISHU_CONFIG} / {@code config/feishu.local.properties}</li>
 * </ol>
 */
public record AppCredentials(String appId, String appSecret, String ownerOpenId, String boundChatId) {
    private static final String APP_ID_ENV = "FEISHU_APP_ID";
    private static final String APP_SECRET_ENV = "FEISHU_APP_SECRET";
    private static final String CREDENTIAL_JSON_PROPERTY = "feishu.credential.json";
    private static final String CREDENTIAL_JSON_ENV = "FEISHU_CREDENTIAL_JSON";
    private static final String SYSTEMD_CREDENTIALS_DIR_ENV = "CREDENTIALS_DIRECTORY";
    private static final String SYSTEMD_FEISHU_CRED_NAME = "quant-feishu";
    private static final String CONFIG_PROPERTY = "feishu.config";
    private static final String CONFIG_ENV = "FEISHU_CONFIG";
    private static final ObjectMapper JSON = new ObjectMapper();

    public AppCredentials(String appId, String appSecret) {
        this(appId, appSecret, null, null);
    }

    public AppCredentials {
        require(appId, "FEISHU_APP_ID / feishu.app.id");
        require(appSecret, "FEISHU_APP_SECRET / feishu.app.secret");
        ownerOpenId = trimToNull(ownerOpenId);
        boundChatId = trimToNull(boundChatId);
    }

    public static AppCredentials load() throws IOException {
        String envId = trimToNull(System.getenv(APP_ID_ENV));
        String envSecret = trimToNull(System.getenv(APP_SECRET_ENV));
        if (envId != null || envSecret != null) {
            if (envId == null || envSecret == null) {
                throw new IOException("飞书环境变量必须同时设置 " + APP_ID_ENV + " 和 " + APP_SECRET_ENV);
            }
            return new AppCredentials(envId, envSecret);
        }

        String explicitCredJson = trimToNull(System.getProperty(CREDENTIAL_JSON_PROPERTY));
        if (explicitCredJson == null) explicitCredJson = trimToNull(System.getenv(CREDENTIAL_JSON_ENV));
        if (explicitCredJson != null) {
            return loadFromBoundJson(Path.of(explicitCredJson));
        }

        String credsDir = trimToNull(System.getenv(SYSTEMD_CREDENTIALS_DIR_ENV));
        if (credsDir != null) {
            Path systemdCred = Path.of(credsDir, SYSTEMD_FEISHU_CRED_NAME);
            if (Files.isRegularFile(systemdCred)) {
                return loadFromBoundJson(systemdCred);
            }
        }

        String configuredPath = trimToNull(System.getProperty(CONFIG_PROPERTY));
        if (configuredPath == null) configuredPath = trimToNull(System.getenv(CONFIG_ENV));
        Path path;
        if (configuredPath != null) {
            path = Path.of(configuredPath);
            if (!Files.isRegularFile(path)) throw new IOException("飞书配置文件不存在: " + path);
        } else {
            path = null;
            for (Path directory = Path.of("").toAbsolutePath().normalize(); directory != null; directory = directory.getParent()) {
                Path candidate = directory.resolve("config/feishu.local.properties");
                if (Files.isRegularFile(candidate)) { path = candidate; break; }
            }
        }
        if (path == null) {
            throw new IOException("找不到飞书配置：设置 " + APP_ID_ENV + "/" + APP_SECRET_ENV
                    + "、挂载 systemd quant-feishu 凭据，或创建 config/feishu.local.properties");
        }
        return loadFromPropertiesFile(path);
    }

    /** 读取并校验云端 systemd LoadCredentialEncrypted=quant-feishu 挂载的 JSON 绑定凭据。 */
    public static AppCredentials loadFromBoundJson(Path path) throws IOException {
        if (!Files.isRegularFile(path)) {
            throw new IOException("飞书绑定凭据文件不存在: " + path);
        }
        JsonNode root = JSON.readTree(Files.readString(path, StandardCharsets.UTF_8));
        if (root == null || !root.isObject()) {
            throw new IOException("飞书绑定凭据不是合法 JSON 对象: " + path);
        }
        String app = trimToNull(root.path("app").asText(null));
        String secret = trimToNull(root.path("secret").asText(null));
        String chat = trimToNull(root.path("chat").asText(null));
        String owner = trimToNull(root.path("owner").asText(null));
        String bound = trimToNull(root.path("bound").asText(null));
        if (app == null || secret == null || chat == null || owner == null || bound == null) {
            throw new IOException("飞书绑定凭据缺少必要字段（app/secret/chat/owner/bound）");
        }
        String expectedHash = sha256Hex(app + "|" + chat + "|" + owner);
        if (!expectedHash.equalsIgnoreCase(bound)) {
            throw new SecurityException("飞书本人绑定校验失败（bound SHA-256 不匹配）");
        }
        return new AppCredentials(app, secret, owner, chat);
    }

    static AppCredentials loadFromPropertiesFile(Path path) throws IOException {
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(path)) { props.load(in); }
        return new AppCredentials(
                firstNonBlank(props.getProperty("feishu.app.id"), props.getProperty("app.id")),
                firstNonBlank(props.getProperty("feishu.app.secret"), props.getProperty("app.secret")),
                props.getProperty("feishu.owner.open-id"),
                props.getProperty("feishu.bound.chat-id"));
    }

    /** 仅用于离线测试：从明确路径读取凭证，避免依赖进程环境变量。 */
    static AppCredentials loadFromPathForTest(Path path) throws IOException {
        return loadFromPropertiesFile(path);
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String firstNonBlank(String first, String second) {
        String value = trimToNull(first);
        return value != null ? value : trimToNull(second);
    }

    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) return null;
        return value.trim();
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少飞书配置: " + name);
    }
}
