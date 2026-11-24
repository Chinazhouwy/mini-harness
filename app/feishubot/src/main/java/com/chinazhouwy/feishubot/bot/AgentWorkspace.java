package com.chinazhouwy.feishubot.bot;

import com.chinazhouwy.feishubot.ProjectPaths;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * 管理 Agent 创建时读取的四份 Markdown。默认模板在应用资源的 {@code bots/<botId>/}。
 * 后台整理结果保存在项目下的 {@code data/feishubot/evolution/profiles/<botId>/<chatId>/}。
 * 读取时逐个文件优先使用私聊版本，缺失时回退到模板。
 * {@code AGENTS.md} 和 {@code SOUL.md} 定义做事规则和角色，
 * {@code USER.md} 和 {@code MEMORY.md} 分别保存用户偏好和长期事实。
 */
@Component
public final class AgentWorkspace {
    public static final List<String> FILES = List.of("AGENTS.md", "SOUL.md", "USER.md", "MEMORY.md");
    private final Path directory;

    public AgentWorkspace() {
        this(ProjectPaths.home().resolve("data/feishubot/evolution"));
    }

    /** 测试指定隔离目录，避免访问真实的私聊文件。 */
    AgentWorkspace(Path directory) {
        this.directory = directory;
    }

    String systemPrompt(String botId, String chatId) {
        var prompt = new StringJoiner("\n\n");
        snapshot(botId, chatId).forEach((name, content) -> {
            if (!content.isBlank()) {
                prompt.add("## " + name + "\n" + content.strip());
            }
        });
        return prompt.toString();
    }

    synchronized Map<String, String> snapshot(String botId, String chatId) {
        var files = new LinkedHashMap<String, String>();
        Path runtime = chatId == null ? null : profile(botId, chatId);
        Path oldProfile = chatId == null ? null : directory.resolve("profiles")
                .resolve(legacyEncodedId(botId)).resolve(legacyEncodedId(chatId));
        try {
            for (String name : FILES) {
                Path file = runtime == null ? null : runtime.resolve(name);
                if (file != null && !Files.exists(file)) {
                    file = oldProfile.resolve(name);
                }
                if (file != null && Files.exists(file)) {
                    files.put(name, Files.readString(file));
                } else {
                    files.put(name,
                            new ClassPathResource("bots/" + botId + "/" + name)
                                .getContentAsString(StandardCharsets.UTF_8)
                    );
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("读取 Agent 工作区失败", e);
        }
        return files;
    }

    /** changes 提供要替换的完整正文，缺失的其他文件用 current 补齐。 */
    synchronized void apply(String botId, String chatId, Map<String, String> current,
                            Map<String, String> changes) throws IOException {
        Path runtime = profile(botId, chatId);
        for (String name : FILES) {
            Path file = runtime.resolve(name);
            if (changes.containsKey(name) || !Files.exists(file)) {
                writeAtomically(file, changes.getOrDefault(name, current.get(name)).strip() + "\n");
            }
        }
    }

    Path pendingDirectory() {
        return directory.resolve("pending");
    }

    private Path profile(String botId, String chatId) {
        validatePathId(botId);
        validatePathId(chatId);
        return directory.resolve("profiles").resolve(botId).resolve(chatId);
    }

    static void validatePathId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("ID 只能包含字母、数字、下划线和连字符");
        }
    }

    /** 兼容旧版已写入的目录和队列项。 */
    static String legacyEncodedId(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    /** 先在同一目录写完整内容，再替换目标文件，避免读取到半写入状态。 */
    static void writeAtomically(Path target, String content) throws IOException {
        Files.createDirectories(target.getParent());
        Path staged = Files.createTempFile(target.getParent(), ".evolution-", ".tmp");
        try {
            Files.writeString(staged, content);
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }
}
