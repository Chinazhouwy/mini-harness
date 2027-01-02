package com.chinazhouwy.feishubot.study;

import com.chinazhouwy.feishubot.persistence.SqliteDatabase;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 基于既有 {@link SqliteDatabase} 的异步研究任务持久化存储。
 *
 * <p>核心并发与一致性保障：
 * <ul>
 *   <li>{@code message_id UNIQUE} 约束确保同一飞书消息至多创建一条研究任务。</li>
 *   <li>每个任务独立租约（{@code lease_owner} + {@code lease_until_ms}）与单调递增 {@code lease_epoch}。</li>
 *   <li>所有续租、结果落库、失败重试与发送确认均以 {@code WHERE job_id=? AND status=? AND lease_epoch=?} 实施过期写隔离。</li>
 * </ul>
 */
public final class StudyJobStore {
    private static final String COLUMNS =
            "job_id, message_id, chat_id, owner_open_id, idea, status, lease_epoch, lease_owner, "
            + "lease_until_ms, run_attempts, max_run_attempts, send_attempts, max_send_attempts, "
            + "next_run_at_ms, result_model, result_text, delivery_uuid, user_notice, last_error_code, "
            + "created_at_ms, updated_at_ms, finished_at_ms";

    private final SqliteDatabase db;

    public StudyJobStore(SqliteDatabase db) {
        this.db = Objects.requireNonNull(db, "db 不能为空");
    }

    public InsertResult insertIfAbsent(String jobId, String messageId, String chatId, String ownerOpenId,
                                       String idea, int maxRunAttempts, int maxSendAttempts,
                                       String deliveryUuid, long nowMs) {
        return db.writeTransaction(conn -> {
            int inserted;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR IGNORE INTO study_jobs (" + COLUMNS + ") "
                    + "VALUES (?, ?, ?, ?, ?, 'QUEUED', 0, NULL, 0, 0, ?, 0, ?, ?, NULL, NULL, ?, NULL, NULL, ?, ?, NULL)")) {
                ps.setString(1, jobId);
                ps.setString(2, messageId);
                ps.setString(3, chatId);
                ps.setString(4, ownerOpenId);
                ps.setString(5, idea);
                ps.setInt(6, maxRunAttempts);
                ps.setInt(7, maxSendAttempts);
                ps.setLong(8, nowMs);
                ps.setString(9, deliveryUuid);
                ps.setLong(10, nowMs);
                ps.setLong(11, nowMs);
                inserted = ps.executeUpdate();
            }
            StudyJob stored = findByMessageId(conn, messageId);
            if (stored == null) {
                throw new IllegalStateException("研究任务登记后未查到记录 messageId=" + messageId);
            }
            return new InsertResult(inserted == 1, stored);
        });
    }

    public Optional<StudyJob> findByJobId(String jobId) {
        return db.read(conn -> Optional.ofNullable(findByJobId(conn, jobId)));
    }

    public Optional<StudyJob> findByMessageId(String messageId) {
        return db.read(conn -> Optional.ofNullable(findByMessageId(conn, messageId)));
    }

    public List<StudyJob> listRecent(String chatId, String ownerOpenId, int limit) {
        int effective = Math.max(1, Math.min(limit, 20));
        return db.read(conn -> {
            List<StudyJob> rows = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT " + COLUMNS + " FROM study_jobs "
                    + "WHERE chat_id = ? AND owner_open_id = ? "
                    + "ORDER BY created_at_ms DESC, rowid DESC LIMIT ?")) {
                ps.setString(1, chatId);
                ps.setString(2, ownerOpenId);
                ps.setInt(3, effective);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(mapRow(rs));
                    }
                }
            }
            return rows;
        });
    }

    /**
     * 原子领取当前绑定会话下一条可执行或可发送的任务（优先投递已出结果的任务，其次接管过期租约，最后领取新排队任务）。
     */
    public Optional<StudyJob> claimNext(String workerId, String boundChatId, String ownerOpenId,
                                        long nowMs, long runLeaseMs, long sendLeaseMs,
                                        String leaseExhaustedNotice) {
        return db.writeTransaction(conn -> {
            while (true) {
                StudyJob candidate = selectNextEligible(conn, boundChatId, ownerOpenId, nowMs);
                if (candidate == null) {
                    return Optional.empty();
                }
                long nextEpoch = candidate.leaseEpoch() + 1;
                switch (candidate.status()) {
                    case READY_TO_SEND -> {
                        if (candidate.sendAttempts() >= candidate.maxSendAttempts()) {
                            markSendExhaustedInTx(conn, candidate, nextEpoch, nowMs, false);
                            continue;
                        }
                        if (claimQueuedOrReady(conn, "SENDING", "READY_TO_SEND", "send_attempts",
                                nextEpoch, workerId, nowMs + sendLeaseMs, nowMs, candidate)) {
                            return Optional.of(findByJobId(conn, candidate.jobId()));
                        }
                        return Optional.empty();
                    }
                    case SENDING -> {
                        if (candidate.sendAttempts() >= candidate.maxSendAttempts()) {
                            markSendExhaustedInTx(conn, candidate, nextEpoch, nowMs, true);
                            continue;
                        }
                        if (claimExpiredLease(conn, "SENDING", "send_attempts",
                                nextEpoch, workerId, nowMs + sendLeaseMs, nowMs, candidate)) {
                            return Optional.of(findByJobId(conn, candidate.jobId()));
                        }
                        return Optional.empty();
                    }
                    case QUEUED -> {
                        if (candidate.runAttempts() >= candidate.maxRunAttempts()) {
                            if (transitionExhaustedRunToSending(conn, candidate, "QUEUED", false,
                                    nextEpoch, workerId, nowMs + sendLeaseMs, leaseExhaustedNotice, nowMs)) {
                                return Optional.of(findByJobId(conn, candidate.jobId()));
                            }
                            return Optional.empty();
                        }
                        if (claimQueuedOrReady(conn, "RUNNING", "QUEUED", "run_attempts",
                                nextEpoch, workerId, nowMs + runLeaseMs, nowMs, candidate)) {
                            return Optional.of(findByJobId(conn, candidate.jobId()));
                        }
                        return Optional.empty();
                    }
                    case RUNNING -> {
                        if (candidate.runAttempts() >= candidate.maxRunAttempts()) {
                            if (transitionExhaustedRunToSending(conn, candidate, "RUNNING", true,
                                    nextEpoch, workerId, nowMs + sendLeaseMs, leaseExhaustedNotice, nowMs)) {
                                return Optional.of(findByJobId(conn, candidate.jobId()));
                            }
                            return Optional.empty();
                        }
                        if (claimExpiredLease(conn, "RUNNING", "run_attempts",
                                nextEpoch, workerId, nowMs + runLeaseMs, nowMs, candidate)) {
                            return Optional.of(findByJobId(conn, candidate.jobId()));
                        }
                        return Optional.empty();
                    }
                    default -> {
                        return Optional.empty();
                    }
                }
            }
        });
    }

    public boolean renewRunLease(String jobId, long leaseEpoch, String workerId, long newLeaseUntilMs, long nowMs) {
        return db.write(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE study_jobs SET lease_until_ms = ?, updated_at_ms = ? "
                    + "WHERE job_id = ? AND status = 'RUNNING' AND lease_epoch = ? AND lease_owner = ?")) {
                ps.setLong(1, newLeaseUntilMs);
                ps.setLong(2, nowMs);
                ps.setString(3, jobId);
                ps.setLong(4, leaseEpoch);
                ps.setString(5, workerId);
                return ps.executeUpdate() == 1;
            }
        });
    }

    /** 先原子保存研究结果再进入发送态；若旧任期已过期则拒绝写回（返回 empty）。 */
    public Optional<StudyJob> saveResultForDelivery(String jobId, long leaseEpoch, String model,
                                                    String formattedText, long sendLeaseUntilMs, long nowMs) {
        return db.writeTransaction(conn -> {
            int updated;
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE study_jobs SET status = 'SENDING', result_model = ?, result_text = ?, "
                    + "user_notice = NULL, last_error_code = NULL, send_attempts = send_attempts + 1, "
                    + "lease_until_ms = ?, updated_at_ms = ? "
                    + "WHERE job_id = ? AND status = 'RUNNING' AND lease_epoch = ?")) {
                ps.setString(1, model);
                ps.setString(2, formattedText);
                ps.setLong(3, sendLeaseUntilMs);
                ps.setLong(4, nowMs);
                ps.setString(5, jobId);
                ps.setLong(6, leaseEpoch);
                updated = ps.executeUpdate();
            }
            if (updated != 1) {
                return Optional.empty();
            }
            return Optional.ofNullable(findByJobId(conn, jobId));
        });
    }

    /** 仅临时错误且未达重试上限时回到 QUEUED，保持同一 job_id 与 delivery_uuid。 */
    public boolean scheduleRunRetry(String jobId, long leaseEpoch, long nextRunAtMs, String errorCode, long nowMs) {
        return db.write(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE study_jobs SET status = 'QUEUED', lease_owner = NULL, lease_until_ms = 0, "
                    + "next_run_at_ms = ?, last_error_code = ?, updated_at_ms = ? "
                    + "WHERE job_id = ? AND status = 'RUNNING' AND lease_epoch = ?")) {
                ps.setLong(1, nextRunAtMs);
                ps.setString(2, errorCode);
                ps.setLong(3, nowMs);
                ps.setString(4, jobId);
                ps.setLong(5, leaseEpoch);
                return ps.executeUpdate() == 1;
            }
        });
    }

    /** 不可重试错误或耗尽重试次数：先保存安全失败通知再进入发送态，避免发送失败时重跑研究。 */
    public Optional<StudyJob> saveFailureForDelivery(String jobId, long leaseEpoch, String userNotice,
                                                     String errorCode, long sendLeaseUntilMs, long nowMs) {
        return db.writeTransaction(conn -> {
            int updated;
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE study_jobs SET status = 'SENDING', result_model = NULL, result_text = NULL, "
                    + "user_notice = ?, last_error_code = ?, send_attempts = send_attempts + 1, "
                    + "lease_until_ms = ?, updated_at_ms = ? "
                    + "WHERE job_id = ? AND status = 'RUNNING' AND lease_epoch = ?")) {
                ps.setString(1, userNotice);
                ps.setString(2, errorCode);
                ps.setLong(3, sendLeaseUntilMs);
                ps.setLong(4, nowMs);
                ps.setString(5, jobId);
                ps.setLong(6, leaseEpoch);
                updated = ps.executeUpdate();
            }
            if (updated != 1) {
                return Optional.empty();
            }
            return Optional.ofNullable(findByJobId(conn, jobId));
        });
    }

    public boolean markDelivered(String jobId, long leaseEpoch, boolean succeededResult, long nowMs) {
        String finalStatus = succeededResult ? Status.DONE.name() : Status.FAILED.name();
        return db.write(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE study_jobs SET status = ?, lease_owner = NULL, lease_until_ms = 0, "
                    + "finished_at_ms = ?, updated_at_ms = ? "
                    + "WHERE job_id = ? AND status = 'SENDING' AND lease_epoch = ?")) {
                ps.setString(1, finalStatus);
                ps.setLong(2, nowMs);
                ps.setLong(3, nowMs);
                ps.setString(4, jobId);
                ps.setLong(5, leaseEpoch);
                return ps.executeUpdate() == 1;
            }
        });
    }

    public boolean recordDeliveryFailure(String jobId, long leaseEpoch, int sendAttempts,
                                         int maxSendAttempts, long nextRetryAtMs, long nowMs) {
        if (sendAttempts < maxSendAttempts) {
            return db.write(conn -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE study_jobs SET status = 'READY_TO_SEND', lease_owner = NULL, lease_until_ms = 0, "
                        + "next_run_at_ms = ?, last_error_code = 'DELIVERY_ERROR', updated_at_ms = ? "
                        + "WHERE job_id = ? AND status = 'SENDING' AND lease_epoch = ?")) {
                    ps.setLong(1, nextRetryAtMs);
                    ps.setLong(2, nowMs);
                    ps.setString(3, jobId);
                    ps.setLong(4, leaseEpoch);
                    return ps.executeUpdate() == 1;
                }
            });
        }
        return db.write(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE study_jobs SET status = 'SEND_FAILED', lease_owner = NULL, lease_until_ms = 0, "
                    + "last_error_code = 'DELIVERY_EXHAUSTED', finished_at_ms = ?, updated_at_ms = ? "
                    + "WHERE job_id = ? AND status = 'SENDING' AND lease_epoch = ?")) {
                ps.setLong(1, nowMs);
                ps.setLong(2, nowMs);
                ps.setString(3, jobId);
                ps.setLong(4, leaseEpoch);
                return ps.executeUpdate() == 1;
            }
        });
    }

    private static StudyJob selectNextEligible(Connection conn, String boundChatId, String ownerOpenId, long nowMs)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + COLUMNS + " FROM study_jobs "
                + "WHERE chat_id = ? AND owner_open_id = ? "
                + "AND ((status = 'READY_TO_SEND' AND next_run_at_ms <= ?) "
                + "  OR (status = 'SENDING' AND lease_until_ms <= ?) "
                + "  OR (status = 'RUNNING' AND lease_until_ms <= ?) "
                + "  OR (status = 'QUEUED' AND next_run_at_ms <= ?)) "
                + "ORDER BY CASE status "
                + "  WHEN 'READY_TO_SEND' THEN 0 "
                + "  WHEN 'SENDING' THEN 1 "
                + "  WHEN 'RUNNING' THEN 2 "
                + "  ELSE 3 END ASC, created_at_ms ASC, job_id ASC LIMIT 1")) {
            ps.setString(1, boundChatId);
            ps.setString(2, ownerOpenId);
            ps.setLong(3, nowMs);
            ps.setLong(4, nowMs);
            ps.setLong(5, nowMs);
            ps.setLong(6, nowMs);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapRow(rs) : null;
            }
        }
    }

    private static boolean claimQueuedOrReady(Connection conn, String targetStatus, String expectedStatus,
                                              String attemptColumn, long nextEpoch, String workerId,
                                              long leaseUntilMs, long nowMs, StudyJob candidate) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE study_jobs SET status = ?, lease_epoch = ?, lease_owner = ?, lease_until_ms = ?, "
                + attemptColumn + " = " + attemptColumn + " + 1, updated_at_ms = ? "
                + "WHERE job_id = ? AND status = ? AND lease_epoch = ?")) {
            ps.setString(1, targetStatus);
            ps.setLong(2, nextEpoch);
            ps.setString(3, workerId);
            ps.setLong(4, leaseUntilMs);
            ps.setLong(5, nowMs);
            ps.setString(6, candidate.jobId());
            ps.setString(7, expectedStatus);
            ps.setLong(8, candidate.leaseEpoch());
            return ps.executeUpdate() == 1;
        }
    }

    private static boolean claimExpiredLease(Connection conn, String status, String attemptColumn,
                                             long nextEpoch, String workerId, long leaseUntilMs,
                                             long nowMs, StudyJob candidate) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE study_jobs SET lease_epoch = ?, lease_owner = ?, lease_until_ms = ?, "
                + attemptColumn + " = " + attemptColumn + " + 1, updated_at_ms = ? "
                + "WHERE job_id = ? AND status = ? AND lease_epoch = ? AND lease_until_ms <= ?")) {
            ps.setLong(1, nextEpoch);
            ps.setString(2, workerId);
            ps.setLong(3, leaseUntilMs);
            ps.setLong(4, nowMs);
            ps.setString(5, candidate.jobId());
            ps.setString(6, status);
            ps.setLong(7, candidate.leaseEpoch());
            ps.setLong(8, nowMs);
            return ps.executeUpdate() == 1;
        }
    }

    private static boolean transitionExhaustedRunToSending(Connection conn, StudyJob candidate, String expectedStatus,
                                                           boolean checkLeaseExpired, long nextEpoch, String workerId,
                                                           long sendLeaseUntilMs, String notice, long nowMs)
            throws SQLException {
        String sql = "UPDATE study_jobs SET status = 'SENDING', lease_epoch = ?, lease_owner = ?, "
                + "lease_until_ms = ?, send_attempts = send_attempts + 1, "
                + "result_model = NULL, result_text = NULL, user_notice = ?, "
                + "last_error_code = 'LEASE_EXHAUSTED', updated_at_ms = ? "
                + "WHERE job_id = ? AND status = ? AND lease_epoch = ?"
                + (checkLeaseExpired ? " AND lease_until_ms <= ?" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nextEpoch);
            ps.setString(2, workerId);
            ps.setLong(3, sendLeaseUntilMs);
            ps.setString(4, notice);
            ps.setLong(5, nowMs);
            ps.setString(6, candidate.jobId());
            ps.setString(7, expectedStatus);
            ps.setLong(8, candidate.leaseEpoch());
            if (checkLeaseExpired) {
                ps.setLong(9, nowMs);
            }
            return ps.executeUpdate() == 1;
        }
    }

    private static void markSendExhaustedInTx(Connection conn, StudyJob candidate, long nextEpoch,
                                              long nowMs, boolean checkLeaseExpired) throws SQLException {
        String sql = "UPDATE study_jobs SET status = 'SEND_FAILED', lease_epoch = ?, lease_owner = NULL, "
                + "lease_until_ms = 0, last_error_code = 'DELIVERY_EXHAUSTED', finished_at_ms = ?, updated_at_ms = ? "
                + "WHERE job_id = ? AND status = ? AND lease_epoch = ?"
                + (checkLeaseExpired ? " AND lease_until_ms <= ?" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nextEpoch);
            ps.setLong(2, nowMs);
            ps.setLong(3, nowMs);
            ps.setString(4, candidate.jobId());
            ps.setString(5, candidate.status().name());
            ps.setLong(6, candidate.leaseEpoch());
            if (checkLeaseExpired) {
                ps.setLong(7, nowMs);
            }
            ps.executeUpdate();
        }
    }

    private static StudyJob findByJobId(Connection conn, String jobId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + COLUMNS + " FROM study_jobs WHERE job_id = ?")) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapRow(rs) : null;
            }
        }
    }

    private static StudyJob findByMessageId(Connection conn, String messageId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + COLUMNS + " FROM study_jobs WHERE message_id = ?")) {
            ps.setString(1, messageId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapRow(rs) : null;
            }
        }
    }

    private static StudyJob mapRow(ResultSet rs) throws SQLException {
        long finRaw = rs.getLong(22);
        Long finishedAtMs = rs.wasNull() ? null : finRaw;
        return new StudyJob(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                Status.valueOf(rs.getString(6)),
                rs.getLong(7),
                rs.getString(8),
                rs.getLong(9),
                rs.getInt(10),
                rs.getInt(11),
                rs.getInt(12),
                rs.getInt(13),
                rs.getLong(14),
                rs.getString(15),
                rs.getString(16),
                rs.getString(17),
                rs.getString(18),
                rs.getString(19),
                rs.getLong(20),
                rs.getLong(21),
                finishedAtMs
        );
    }

    public enum Status {
        QUEUED,
        RUNNING,
        READY_TO_SEND,
        SENDING,
        DONE,
        FAILED,
        SEND_FAILED
    }

    public record InsertResult(boolean created, StudyJob job) {}

    public record StudyJob(
            String jobId,
            String messageId,
            String chatId,
            String ownerOpenId,
            String idea,
            Status status,
            long leaseEpoch,
            String leaseOwner,
            long leaseUntilMs,
            int runAttempts,
            int maxRunAttempts,
            int sendAttempts,
            int maxSendAttempts,
            long nextRunAtMs,
            String resultModel,
            String resultText,
            String deliveryUuid,
            String userNotice,
            String lastErrorCode,
            long createdAtMs,
            long updatedAtMs,
            Long finishedAtMs
    ) {
        public String shortId() {
            return jobId != null && jobId.length() >= 8 ? jobId.substring(0, 8) : String.valueOf(jobId);
        }

        public boolean isSucceededResult() {
            return resultModel != null && !resultModel.isBlank()
                    && resultText != null && !resultText.isBlank();
        }

        public String outgoingText() {
            return isSucceededResult() ? resultText : userNotice;
        }
    }
}
