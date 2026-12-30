package com.chinazhouwy.feishubot.persistence;

import com.chinazhouwy.feishubot.ProjectPaths;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.state.VersionedState;
import io.agentscope.core.util.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 基于 SQLite WAL 的 AgentScope 2.1 {@link AgentStateStore} 实现。
 *
 * <p>特性：
 * <ul>
 *   <li>完整实现乐观并发控制（{@link #supportsVersioning()} = {@code true}、{@link #getVersioned}、{@link #saveIfVersion}）。</li>
 *   <li>兼容旧版 {@code JsonFileAgentStateStore} 目录：首次访问尚未迁入 SQLite 的会话时，自动按原状态键导入（R-001 A6）。</li>
 *   <li>序列化复用 AgentScope {@link JsonUtils#getJsonCodec()}，保证多态 {@code Msg}/{@code ContentBlock} 完整还原。</li>
 * </ul>
 */
@Component
public final class SqliteAgentStateStore implements AgentStateStore {
    private static final Logger log = LoggerFactory.getLogger(SqliteAgentStateStore.class);
    private static final String ANON_USER = "__anon__";
    private static final Pattern SAFE_FILENAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_\\-.]+$");

    private final SqliteDatabase db;
    private final Path legacyJsonDir;
    private final Set<String> checkedLegacySessions = ConcurrentHashMap.newKeySet();

    @Autowired
    public SqliteAgentStateStore(
            SqliteDatabase db,
            @Value("${feishu.state.dir:logs/feishu-agent-state}") String legacyStateDir) {
        this(db, resolveLegacyDir(legacyStateDir));
    }

    /** 测试用构造函数，可传 null 禁用旧 JSON 目录回迁，或传临时目录验证 R-001 A6 升级迁移。 */
    public SqliteAgentStateStore(SqliteDatabase db, Path legacyJsonDir) {
        this.db = db;
        this.legacyJsonDir = legacyJsonDir == null ? null : legacyJsonDir.toAbsolutePath().normalize();
    }

    @Override
    public boolean supportsVersioning() {
        return true;
    }

    @Override
    public void save(String userId, String sessionId, String key, State value) {
        saveIfVersion(userId, sessionId, key, value, UNVERSIONED);
    }

    @Override
    public <T extends State> VersionedState<T> getVersioned(
            String userId, String sessionId, String key, Class<T> type) {
        String normUser = normalizeUser(userId);
        String normSession = requireSessionId(sessionId);
        maybeImportLegacySession(normUser, normSession);
        return db.read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT payload, version FROM agent_states " +
                    "WHERE user_id = ? AND session_id = ? AND state_key = ? AND is_list = 0")) {
                ps.setString(1, normUser);
                ps.setString(2, normSession);
                ps.setString(3, key);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return new VersionedState<>(null, 0L);
                    }
                    T value = JsonUtils.getJsonCodec().fromJson(rs.getString(1), type);
                    long version = rs.getLong(2);
                    return new VersionedState<>(value, version);
                }
            }
        });
    }

    @Override
    public long saveIfVersion(
            String userId, String sessionId, String key, State value, long expectedVersion) {
        String normUser = normalizeUser(userId);
        String normSession = requireSessionId(sessionId);
        String json = JsonUtils.getJsonCodec().toJson(value);
        long now = System.currentTimeMillis();

        if (expectedVersion == UNVERSIONED) {
            return db.writeTransaction(conn -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO agent_states (user_id, session_id, state_key, is_list, payload, version, updated_at) " +
                        "VALUES (?, ?, ?, 0, ?, 1, ?) " +
                        "ON CONFLICT(user_id, session_id, state_key, is_list) " +
                        "DO UPDATE SET payload = excluded.payload, version = agent_states.version + 1, updated_at = excluded.updated_at")) {
                    ps.setString(1, normUser);
                    ps.setString(2, normSession);
                    ps.setString(3, key);
                    ps.setString(4, json);
                    ps.setLong(5, now);
                    ps.executeUpdate();
                }
                try (PreparedStatement q = conn.prepareStatement(
                        "SELECT version FROM agent_states WHERE user_id = ? AND session_id = ? AND state_key = ? AND is_list = 0")) {
                    q.setString(1, normUser);
                    q.setString(2, normSession);
                    q.setString(3, key);
                    try (ResultSet rs = q.executeQuery()) {
                        return rs.next() ? rs.getLong(1) : 1L;
                    }
                }
            });
        }

        if (expectedVersion == 0L) {
            return db.writeTransaction(conn -> {
                long existingVersion = -1L;
                try (PreparedStatement q = conn.prepareStatement(
                        "SELECT version FROM agent_states WHERE user_id = ? AND session_id = ? AND state_key = ? AND is_list = 0")) {
                    q.setString(1, normUser);
                    q.setString(2, normSession);
                    q.setString(3, key);
                    try (ResultSet rs = q.executeQuery()) {
                        if (rs.next()) {
                            existingVersion = rs.getLong(1);
                        }
                    }
                }
                if (existingVersion > 0L) {
                    return UNVERSIONED;
                }
                if (existingVersion == 0L) {
                    try (PreparedStatement up = conn.prepareStatement(
                            "UPDATE agent_states SET payload = ?, version = 1, updated_at = ? " +
                            "WHERE user_id = ? AND session_id = ? AND state_key = ? AND is_list = 0 AND version = 0")) {
                        up.setString(1, json);
                        up.setLong(2, now);
                        up.setString(3, normUser);
                        up.setString(4, normSession);
                        up.setString(5, key);
                        return up.executeUpdate() == 1 ? 1L : UNVERSIONED;
                    }
                }
                try (PreparedStatement ins = conn.prepareStatement(
                        "INSERT INTO agent_states (user_id, session_id, state_key, is_list, payload, version, updated_at) " +
                        "VALUES (?, ?, ?, 0, ?, 1, ?)")) {
                    ins.setString(1, normUser);
                    ins.setString(2, normSession);
                    ins.setString(3, key);
                    ins.setString(4, json);
                    ins.setLong(5, now);
                    ins.executeUpdate();
                    return 1L;
                }
            });
        }

        return db.write(conn -> {
            try (PreparedStatement up = conn.prepareStatement(
                    "UPDATE agent_states SET payload = ?, version = version + 1, updated_at = ? " +
                    "WHERE user_id = ? AND session_id = ? AND state_key = ? AND is_list = 0 AND version = ?")) {
                up.setString(1, json);
                up.setLong(2, now);
                up.setString(3, normUser);
                up.setString(4, normSession);
                up.setString(5, key);
                up.setLong(6, expectedVersion);
                return up.executeUpdate() == 1 ? expectedVersion + 1L : UNVERSIONED;
            }
        });
    }

    @Override
    public void save(String userId, String sessionId, String key, List<? extends State> values) {
        String normUser = normalizeUser(userId);
        String normSession = requireSessionId(sessionId);
        StringBuilder jsonl = new StringBuilder();
        if (values != null) {
            for (State item : values) {
                jsonl.append(JsonUtils.getJsonCodec().toJson(item)).append('\n');
            }
        }
        long now = System.currentTimeMillis();
        db.write(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO agent_states (user_id, session_id, state_key, is_list, payload, version, updated_at) " +
                    "VALUES (?, ?, ?, 1, ?, 1, ?) " +
                    "ON CONFLICT(user_id, session_id, state_key, is_list) " +
                    "DO UPDATE SET payload = excluded.payload, version = agent_states.version + 1, updated_at = excluded.updated_at")) {
                ps.setString(1, normUser);
                ps.setString(2, normSession);
                ps.setString(3, key);
                ps.setString(4, jsonl.toString());
                ps.setLong(5, now);
                ps.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public <T extends State> Optional<T> get(String userId, String sessionId, String key, Class<T> type) {
        VersionedState<T> versioned = getVersioned(userId, sessionId, key, type);
        return Optional.ofNullable(versioned.value());
    }

    @Override
    public <T extends State> List<T> getList(String userId, String sessionId, String key, Class<T> type) {
        String normUser = normalizeUser(userId);
        String normSession = requireSessionId(sessionId);
        maybeImportLegacySession(normUser, normSession);
        String payload = db.read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT payload FROM agent_states " +
                    "WHERE user_id = ? AND session_id = ? AND state_key = ? AND is_list = 1")) {
                ps.setString(1, normUser);
                ps.setString(2, normSession);
                ps.setString(3, key);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        });
        if (payload == null || payload.isBlank()) {
            return List.of();
        }
        List<T> result = new ArrayList<>();
        for (String line : payload.split("\r?\n")) {
            if (!line.isBlank()) {
                result.add(JsonUtils.getJsonCodec().fromJson(line, type));
            }
        }
        return result;
    }

    @Override
    public boolean exists(String userId, String sessionId) {
        String normUser = normalizeUser(userId);
        String normSession = requireSessionId(sessionId);
        maybeImportLegacySession(normUser, normSession);
        return db.read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM agent_states WHERE user_id = ? AND session_id = ? LIMIT 1")) {
                ps.setString(1, normUser);
                ps.setString(2, normSession);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        });
    }

    @Override
    public void delete(String userId, String sessionId) {
        String normUser = normalizeUser(userId);
        String normSession = requireSessionId(sessionId);
        checkedLegacySessions.add(normUser + "\u0000" + normSession);
        db.write(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM agent_states WHERE user_id = ? AND session_id = ?")) {
                ps.setString(1, normUser);
                ps.setString(2, normSession);
                ps.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public void delete(String userId, String sessionId, String key) {
        String normUser = normalizeUser(userId);
        String normSession = requireSessionId(sessionId);
        db.write(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM agent_states WHERE user_id = ? AND session_id = ? AND state_key = ?")) {
                ps.setString(1, normUser);
                ps.setString(2, normSession);
                ps.setString(3, key);
                ps.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public Set<String> listSessionIds(String userId) {
        String normUser = normalizeUser(userId);
        Set<String> sessions = db.read(conn -> {
            Set<String> ids = new HashSet<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT DISTINCT session_id FROM agent_states WHERE user_id = ?")) {
                ps.setString(1, normUser);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ids.add(rs.getString(1));
                    }
                }
            }
            return ids;
        });
        if (legacyJsonDir != null) {
            Path userDir = legacyJsonDir.resolve(safeSegment(normUser));
            if (Files.isDirectory(userDir)) {
                try (var dirs = Files.list(userDir)) {
                    dirs.filter(Files::isDirectory)
                            .map(p -> decodeSegment(p.getFileName().toString()))
                            .forEach(sessions::add);
                } catch (IOException e) {
                    log.warn("扫描旧 JSON 会话目录失败 dir={}", userDir, e);
                }
            }
        }
        return sessions;
    }

    /** 兼容旧版 JsonFileAgentStateStore：按需将旧会话无损导入 SQLite（不覆盖已存在的 SQLite 数据）。 */
    private void maybeImportLegacySession(String normUser, String normSession) {
        if (legacyJsonDir == null) {
            return;
        }
        String cacheKey = normUser + "\u0000" + normSession;
        if (!checkedLegacySessions.add(cacheKey)) {
            return;
        }
        Path sessionDir = legacyJsonDir.resolve(safeSegment(normUser)).resolve(safeSegment(normSession));
        if (!Files.isDirectory(sessionDir)) {
            return;
        }
        try (var stream = Files.list(sessionDir)) {
            List<Path> files = stream.filter(Files::isRegularFile).toList();
            if (files.isEmpty()) {
                return;
            }
            long now = System.currentTimeMillis();
            int imported = db.writeTransaction(conn -> {
                int count = 0;
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT OR IGNORE INTO agent_states (user_id, session_id, state_key, is_list, payload, version, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, 0, ?)")) {
                    for (Path file : files) {
                        String fileName = file.getFileName().toString();
                        int isList;
                        String key;
                        if (fileName.endsWith(".json")) {
                            isList = 0;
                            key = fileName.substring(0, fileName.length() - 5);
                        } else if (fileName.endsWith(".jsonl")) {
                            isList = 1;
                            key = fileName.substring(0, fileName.length() - 6);
                        } else {
                            continue;
                        }
                        String content = Files.readString(file, StandardCharsets.UTF_8);
                        ps.setString(1, normUser);
                        ps.setString(2, normSession);
                        ps.setString(3, key);
                        ps.setInt(4, isList);
                        ps.setString(5, content);
                        ps.setLong(6, now);
                        count += ps.executeUpdate();
                    }
                } catch (IOException ioEx) {
                    throw new RuntimeException("读取旧 JSON 状态文件失败", ioEx);
                }
                return count;
            });
            if (imported > 0) {
                log.info("已从旧 JSON 状态目录平滑迁移会话 sessionId={} keys={}", normSession, imported);
            }
        } catch (IOException e) {
            log.warn("迁移旧 JSON 状态失败 sessionId={}", normSession, e);
        }
    }

    private static Path resolveLegacyDir(String dir) {
        if (dir == null || dir.isBlank()) {
            return null;
        }
        Path p = Path.of(dir);
        return p.isAbsolute() ? p : ProjectPaths.home().resolve(p);
    }

    private static String normalizeUser(String userId) {
        return (userId == null || userId.isBlank()) ? ANON_USER : userId;
    }

    private static String requireSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId 不能为空");
        }
        return sessionId;
    }

    /** 与 AgentScope JsonFileAgentStateStore.safeSegment 保持逐字节一致。 */
    private static String safeSegment(String raw) {
        if (SAFE_FILENAME_PATTERN.matcher(raw).matches() && !"..".equals(raw) && !".".equals(raw)) {
            return raw;
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeSegment(String encoded) {
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
            if (safeSegment(decoded).equals(encoded)) {
                return decoded;
            }
        } catch (IllegalArgumentException ignored) {
        }
        return encoded;
    }
}
