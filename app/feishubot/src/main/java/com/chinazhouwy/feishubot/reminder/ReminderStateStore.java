package com.chinazhouwy.feishubot.reminder;

import com.chinazhouwy.feishubot.persistence.SqliteDatabase;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/** 基于 SQLite WAL 的观察提醒投递幂等表、每日反馈状态表、行情对比快照表与边沿触发记录表。 */
@Component
public final class ReminderStateStore {
    private final SqliteDatabase db;

    public ReminderStateStore(SqliteDatabase db) {
        this.db = db;
    }

    public boolean isDelivered(LocalDate day, String slot) {
        String key = daySlotKey(day, slot);
        return db.read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM reminder_deliveries WHERE day_slot = ?")) {
                ps.setString(1, key);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        });
    }

    public boolean recordDelivery(LocalDate day, String slot, String label, String messageId, String chatId, String kind) {
        String key = daySlotKey(day, slot);
        long now = System.currentTimeMillis();
        return db.write(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR IGNORE INTO reminder_deliveries " +
                    "(day_slot, label, message_id, chat_id, day, kind, sent_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, key);
                ps.setString(2, label);
                ps.setString(3, messageId == null ? "" : messageId);
                ps.setString(4, chatId);
                ps.setString(5, day.toString());
                ps.setString(6, kind);
                ps.setLong(7, now);
                return ps.executeUpdate() == 1;
            }
        });
    }

    public boolean isKnownInteractiveCard(String messageId, String chatId, LocalDate day) {
        if (messageId == null || messageId.isBlank() || chatId == null || chatId.isBlank()) {
            return false;
        }
        return db.read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM reminder_deliveries WHERE message_id = ? AND chat_id = ? AND day = ? AND kind = 'interactive'")) {
                ps.setString(1, messageId);
                ps.setString(2, chatId);
                ps.setString(3, day.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        });
    }

    public boolean recordFeedback(String eventKey, String chatId, LocalDate day,
                                  ReminderControlPolicy.ParsedFeedback fb, String rawLabel, String detail) {
        String key = chatId + "#" + day + "#" + fb.scope();
        boolean global = ReminderControlPolicy.GLOBAL_SCOPE.equals(fb.scope());
        long now = System.currentTimeMillis();
        return db.writeTransaction(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR IGNORE INTO reminder_controls " +
                    "(event_key, chat_id, day, mode, label, detail, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, global ? eventKey : "item:" + eventKey);
                ps.setString(2, chatId);
                ps.setString(3, day.toString());
                ps.setString(4, fb.mode());
                ps.setString(5, rawLabel);
                ps.setString(6, detail);
                ps.setLong(7, now);
                if (ps.executeUpdate() == 0) return false;
            }
            if ("wait".equals(fb.mode())) return true;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR REPLACE INTO reminder_item_states " +
                    "(chat_day_scope, chat_id, day, scope, mode, label, filled_amount, filled_unit, " +
                    "remaining_amount, remaining_unit, fill_price, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, key);
                ps.setString(2, chatId);
                ps.setString(3, day.toString());
                ps.setString(4, fb.scope());
                ps.setString(5, fb.mode());
                ps.setString(6, rawLabel);
                ps.setString(7, fb.filledAmount() == null ? null : fb.filledAmount().toPlainString());
                ps.setString(8, fb.filledUnit());
                ps.setString(9, fb.remainingAmount() == null ? null : fb.remainingAmount().toPlainString());
                ps.setString(10, fb.remainingUnit());
                ps.setString(11, fb.fillPrice() == null ? null : fb.fillPrice().toPlainString());
                ps.setLong(12, now);
                ps.executeUpdate();
                return true;
            }
        });
    }

    public Optional<ControlRecord> latestControl(String chatId, LocalDate day) {
        return db.read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT event_key, chat_id, day, mode, label, detail, created_at " +
                    "FROM reminder_controls WHERE chat_id = ? AND day = ? " +
                    "AND event_key NOT LIKE 'item:%' AND mode <> 'wait' " +
                    "ORDER BY created_at DESC, rowid DESC LIMIT 1")) {
                ps.setString(1, chatId);
                ps.setString(2, day.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return Optional.empty();
                    return Optional.of(new ControlRecord(
                            rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getString(4), rs.getString(5), rs.getString(6), rs.getLong(7)));
                }
            }
        });
    }

    public int deliveredCount(String chatId, LocalDate day) {
        return db.read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM reminder_deliveries WHERE chat_id = ? AND day = ?")) {
                ps.setString(1, chatId);
                ps.setString(2, day.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        });
    }

    /** 读取当日上次记录的行情快照 JSON，用于尾盘逐分钟真实对比变化。 */
    public Optional<String> loadLastSnapshot(LocalDate day, String chatId) {
        String key = day + "#" + chatId;
        return db.read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT snapshot_json FROM reminder_snapshots WHERE day_chat = ?")) {
                ps.setString(1, key);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
                }
            }
        });
    }

    public void saveLastSnapshot(LocalDate day, String chatId, String snapshotJson) {
        String key = day + "#" + chatId;
        long now = System.currentTimeMillis();
        db.write(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR REPLACE INTO reminder_snapshots (day_chat, snapshot_json, updated_at) VALUES (?, ?, ?)")) {
                ps.setString(1, key);
                ps.setString(2, snapshotJson);
                ps.setLong(3, now);
                ps.executeUpdate();
                return null;
            }
        });
    }

    /** 边沿触发同步：同一条件持续满足不重复触发，解除后可再次触发。 */
    public Set<String> syncActiveTriggers(String category, Set<String> activeKeys) {
        long now = System.currentTimeMillis();
        return db.writeTransaction(conn -> {
            Set<String> previous = new HashSet<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT trigger_key FROM reminder_triggers WHERE category = ?")) {
                ps.setString(1, category);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) previous.add(rs.getString(1));
                }
            }
            Set<String> newlyTriggered = new HashSet<>();
            for (String key : activeKeys) {
                if (!previous.contains(key)) {
                    newlyTriggered.add(key);
                    try (PreparedStatement ins = conn.prepareStatement(
                            "INSERT OR IGNORE INTO reminder_triggers (trigger_key, category, first_seen_at) VALUES (?, ?, ?)")) {
                        ins.setString(1, key);
                        ins.setString(2, category);
                        ins.setLong(3, now);
                        ins.executeUpdate();
                    }
                }
            }
            for (String old : previous) {
                if (!activeKeys.contains(old)) {
                    try (PreparedStatement del = conn.prepareStatement(
                            "DELETE FROM reminder_triggers WHERE trigger_key = ? AND category = ?")) {
                        del.setString(1, old);
                        del.setString(2, category);
                        del.executeUpdate();
                    }
                }
            }
            return newlyTriggered;
        });
    }

    private static String daySlotKey(LocalDate day, String slot) {
        return day + "#" + slot;
    }

    public record ControlRecord(
            String eventKey, String chatId, String day,
            String mode, String label, String detail, long createdAt) {}

    public Optional<ItemState> itemState(String chatId, LocalDate day, String scope) {
        String key = chatId + "#" + day + "#" + scope;
        return db.read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT scope, mode, label, filled_amount, filled_unit, remaining_amount, remaining_unit, fill_price, updated_at " +
                    "FROM reminder_item_states WHERE chat_day_scope = ?")) {
                ps.setString(1, key);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return Optional.empty();
                    return Optional.of(new ItemState(
                            rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getString(4), rs.getString(5), rs.getString(6),
                            rs.getString(7), rs.getString(8), rs.getLong(9)));
                }
            }
        });
    }

    public record ItemState(
            String scope, String mode, String label,
            String filledAmount, String filledUnit,
            String remainingAmount, String remainingUnit,
            String fillPrice, long updatedAt) {}
}
