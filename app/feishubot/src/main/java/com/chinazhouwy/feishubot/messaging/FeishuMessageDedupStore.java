package com.chinazhouwy.feishubot.messaging;

import com.chinazhouwy.feishubot.persistence.SqliteDatabase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.time.Duration;

/**
 * 基于 SQLite 主键约束的飞书 {@code message_id} 幂等去重表。
 * 防御 WebSocket 重连重投或并发重复派发，重启后仍保持去重状态。
 */
@Component
public final class FeishuMessageDedupStore {
    private static final Logger log = LoggerFactory.getLogger(FeishuMessageDedupStore.class);

    private final SqliteDatabase db;
    private final int retentionDays;

    @Autowired
    public FeishuMessageDedupStore(
            SqliteDatabase db,
            @Value("${feishu.dedup.retention-days:7}") int retentionDays) {
        this.db = db;
        this.retentionDays = Math.max(1, retentionDays);
    }

    /** 原子登记 messageId；首次见到返回 {@code true}，重复投递返回 {@code false}。 */
    public boolean tryClaim(String messageId, String chatId) {
        if (messageId == null || messageId.isBlank()) {
            return true;
        }
        long now = System.currentTimeMillis();
        int inserted = db.write(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR IGNORE INTO feishu_dedup (message_id, chat_id, first_seen_ms) VALUES (?, ?, ?)")) {
                ps.setString(1, messageId);
                ps.setString(2, chatId == null ? "-" : chatId);
                ps.setLong(3, now);
                return ps.executeUpdate();
            }
        });
        return inserted == 1;
    }

    @Scheduled(fixedDelayString = "${feishu.dedup.prune-interval-ms:3600000}")
    public int pruneExpired() {
        long cutoff = System.currentTimeMillis() - Duration.ofDays(retentionDays).toMillis();
        return pruneBefore(cutoff);
    }

    public int pruneBefore(long cutoffEpochMs) {
        if (db.isClosed()) return 0;
        int deleted = db.write(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM feishu_dedup WHERE first_seen_ms < ?")) {
                ps.setLong(1, cutoffEpochMs);
                return ps.executeUpdate();
            }
        });
        if (deleted > 0) {
            log.info("已清理过期飞书消息去重记录 count={}", deleted);
        }
        return deleted;
    }
}
