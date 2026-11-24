package com.chinazhouwy.feishubot.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

public record ModelConfig(
        String apiKey,
        String baseUrl,
        String model
) {

    public static ModelConfig loadProperties() throws IOException {
        Properties props = new Properties();
        String configuredPath = System.getProperty("miniharness.config");
        if (configuredPath == null || configuredPath.isBlank()) {
            configuredPath = System.getenv("MINIHARNESS_CONFIG");
        }
        if (configuredPath != null && !configuredPath.isBlank()) {
            // 显式指定的文件不存在时直接报错，避免悄悄使用另一份模型配置。
            try (InputStream in = Files.newInputStream(Path.of(configuredPath))) {
                props.load(in);
            }
        } else {
            Path config = findProjectFile("config/openrouter.local.properties");
            try (InputStream in = config != null ? Files.newInputStream(config)
                    : ModelConfig.class.getClassLoader().getResourceAsStream("openrouter.local.properties")) {
                if (in == null) {
                    throw new IOException("找不到 config/openrouter.local.properties；也可设置 MINIHARNESS_CONFIG");
                }
                props.load(in);
            }
        }
        return new ModelConfig(
                props.getProperty("miniharness.api.key", props.getProperty("openrouter.api.key")),
                props.getProperty("miniharness.base.url", props.getProperty("openrouter.base.url")),
                props.getProperty("miniharness.model", props.getProperty("openrouter.model"))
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

}
