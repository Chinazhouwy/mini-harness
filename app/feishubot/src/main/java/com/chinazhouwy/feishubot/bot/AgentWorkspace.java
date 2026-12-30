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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 管理每个会话的四份 Markdown 画像（AGENTS.md / SOUL.md / USER.md / MEMORY.md）。
 *
 * <p>性能优化：
 * <ul>
 *   <li>使用 {@link ReentrantReadWriteLock} 替代 synchronized：多会话并发读取画像互不阻塞，且不 pinning 虚拟线程。</li>
 *   <li>默认 classpath 模板只读一次并常驻缓存；私聊覆盖文件按需实时读取，确保两轮之间编辑立即可见（R-001 A3）。</li>
 * </ul>
 */
@Component
public final class AgentWorkspace {
    public static final List<String> FILES = List.of("AGENTS.md", "SOUL.md", "USER.md", "MEMORY.md");

    private final Path directory;
    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
    private final ConcurrentHashMap<String, String> templateCache = new ConcurrentHashMap<>();

    public AgentWorkspace() {
        this(ProjectPaths.home().resolve("data/feishubot/evolution"));
    }

    /** 测试指定隔离目录，避免访问真实的私聊文件。 */
    public AgentWorkspace(Path directory) {
        this.directory = directory;
    }

    public String systemPrompt(String botId, String chatId) {
        var prompt = new StringJoiner("\n\n");
        snapshot(botId, chatId).forEach((name, content) -> {
            if (!content.isBlank()) {
                prompt.add("## " + name + "\n" + content.strip());
            }
        });
        return prompt.toString();
    }

    public Map<String, String> snapshot(String botId, String chatId) {
        rwLock.readLock().lock();
        try {
            var files = new LinkedHashMap<String, String>();
            Path runtime = chatId == null ? null : profile(botId, chatId);
            Path oldProfile = chatId == null ? null : directory.resolve("profiles")
                    .resolve(legacyEncodedId(botId)).resolve(legacyEncodedId(chatId));
            for (String name : FILES) {
                Path file = runtime == null ? null : runtime.resolve(name);
                if (file != null && !Files.exists(file)) {
                    file = oldProfile.resolve(name);
                }
                if (file != null && Files.exists(file)) {
                    files.put(name, Files.readString(file, StandardCharsets.UTF_8));
                } else {
                    files.put(name, defaultTemplate(botId, name));
                }
            }
            return files;
        } catch (IOException e) {
            throw new UncheckedIOException("读取 Agent 工作区失败", e);
        } finally {
            rwLock.readLock().unlock();
        }
    }

    /** changes 提供要替换的完整正文，缺失的其他文件用 current 补齐。 */
    public void apply(String botId, String chatId, Map<String, String> current,
                      Map<String, String> changes) throws IOException {
        rwLock.writeLock().lock();
        try {
            Path runtime = profile(botId, chatId);
            for (String name : FILES) {
                Path file = runtime.resolve(name);
                if (changes.containsKey(name) || !Files.exists(file)) {
                    writeAtomically(file, changes.getOrDefault(name, current.get(name)).strip() + "\n");
                }
            }
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    public Path pendingDirectory() {
        return directory.resolve("pending");
    }

    public Path profileDir(String botId, String chatId) {
        return profile(botId, chatId);
    }

    private String defaultTemplate(String botId, String name) {
        String key = "bots/" + botId + "/" + name;
        return templateCache.computeIfAbsent(key, resourcePath -> {
            try {
                return new ClassPathResource(resourcePath).getContentAsString(StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException("读取默认画像模板失败: " + resourcePath, e);
            }
        });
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

    static String legacyEncodedId(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    /** 先在同一目录写完整内容，再原子替换目标文件，避免读取到半写入状态。 */
    public static void writeAtomically(Path target, String content) throws IOException {
        Files.createDirectories(target.getParent());
        Path staged = Files.createTempFile(target.getParent(), ".evolution-", ".tmp");
        try {
            Files.writeString(staged, content, StandardCharsets.UTF_8);
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }
}
