package com.chinazhouwy.feishubot.schedule;

import com.chinazhouwy.feishubot.persistence.SqliteDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/** 基于 SQLite 的定时任务持久化仓储，兼容旧版 scheduled-tasks.json 首次自动导入。 */
final class ScheduledTaskStore {
    private static final Logger log = LoggerFactory.getLogger(ScheduledTaskStore.class);

    private final SqliteDatabase db;
    private final Path legacyJsonFile;

    ScheduledTaskStore(SqliteDatabase db, Path legacyJsonFile) {
        this.db = db;
        this.legacyJsonFile = legacyJsonFile;
    }

    List<SchedTask> load() {
        importLegacyJsonIfEmpty();
        return db.read(conn -> {
            List<SchedTask> out = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT task_id, bot_id, cron, zone_id, instruction, chat_id, enabled " +
                    "FROM scheduled_tasks ORDER BY updated_at ASC, task_id ASC")) {
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new SchedTask(
                                rs.getString(1),
                                rs.getString(2),
                                rs.getString(3),
                                ZoneId.of(rs.getString(4)),
                                rs.getString(5),
                                rs.getString(6),
                                rs.getInt(7) != 0
                        ));
                    }
                }
            }
            return out;
        });
    }

    void upsert(SchedTask task) {
        long now = System.currentTimeMillis();
        db.write(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO scheduled_tasks (task_id, bot_id, cron, zone_id, instruction, chat_id, enabled, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT(task_id) DO UPDATE SET " +
                    "bot_id = excluded.bot_id, cron = excluded.cron, zone_id = excluded.zone_id, " +
                    "instruction = excluded.instruction, chat_id = excluded.chat_id, " +
                    "enabled = excluded.enabled, updated_at = excluded.updated_at")) {
                ps.setString(1, task.taskId());
                ps.setString(2, task.botId());
                ps.setString(3, task.cron());
                ps.setString(4, task.zoneId().getId());
                ps.setString(5, task.instruction());
                ps.setString(6, task.chatId());
                ps.setInt(7, task.enabled() ? 1 : 0);
                ps.setLong(8, now);
                ps.executeUpdate();
                return null;
            }
        });
    }

    private void importLegacyJsonIfEmpty() {
        if (legacyJsonFile == null || !Files.isRegularFile(legacyJsonFile)) {
            return;
        }
        int existing = db.read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM scheduled_tasks");
                 ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        });
        if (existing > 0) {
            return;
        }
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        try (var input = Files.newInputStream(legacyJsonFile)) {
            List<SchedTask> legacy = mapper.readerForListOf(SchedTask.class).readValue(input);
            if (legacy == null || legacy.isEmpty()) return;
            long now = System.currentTimeMillis();
            db.writeTransaction(conn -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT OR IGNORE INTO scheduled_tasks (task_id, bot_id, cron, zone_id, instruction, chat_id, enabled, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                    for (SchedTask t : legacy) {
                        ps.setString(1, t.taskId());
                        ps.setString(2, t.botId());
                        ps.setString(3, t.cron());
                        ps.setString(4, t.zoneId().getId());
                        ps.setString(5, t.instruction());
                        ps.setString(6, t.chatId());
                        ps.setInt(7, t.enabled() ? 1 : 0);
                        ps.setLong(8, now);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                return legacy.size();
            });
            log.info("已从旧版 JSON 导入定时任务到 SQLite count={} file={}", legacy.size(), legacyJsonFile);
        } catch (IOException e) {
            log.warn("导入旧版定时任务 JSON 失败 file={}", legacyJsonFile, e);
        }
    }
}
