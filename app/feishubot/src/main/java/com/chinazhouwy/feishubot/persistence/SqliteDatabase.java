package com.chinazhouwy.feishubot.persistence;

import com.chinazhouwy.feishubot.ProjectPaths;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 单机嵌入式 SQLite WAL 数据库管理器。
 *
 * <p>面向 Java 21 虚拟线程与 2C4G 低内存场景做三项核心优化：
 * <ul>
 *   <li>单写连接 + {@link ReentrantLock} 串行写：避免 JVM 内写锁竞争引发 SQLITE_BUSY，同时不 pinning 虚拟线程载体线程。</li>
 *   <li>固定小规模只读连接池（{@code PRAGMA query_only = ON}）：在 WAL 模式下与写入完全并发，且不引入 HikariCP 等重依赖。</li>
 *   <li>事务统一使用 {@code BEGIN IMMEDIATE}，避免多语句事务从读锁升级写锁时跳过 {@code busy_timeout}。</li>
 * </ul>
 */
@Component
public final class SqliteDatabase implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(SqliteDatabase.class);
    private static final int READ_POOL_SIZE = 4;

    private final Path dbPath;
    private final String jdbcUrl;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final Connection writeConnection;
    private final ArrayBlockingQueue<Connection> readPool;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    @Autowired
    public SqliteDatabase(@Value("${feishu.db.path:data/feishubot/miniharness.db}") String configuredPath) {
        this(resolvePath(configuredPath));
    }

    /** 测试可直接传入临时目录中的 db 文件路径。 */
    public SqliteDatabase(Path dbPath) {
        this.dbPath = dbPath.toAbsolutePath().normalize();
        try {
            Path parent = this.dbPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("无法创建 SQLite 目录: " + this.dbPath, e);
        }
        this.jdbcUrl = "jdbc:sqlite:" + this.dbPath;
        try {
            this.writeConnection = openConnection(false);
            initSchema(this.writeConnection);
            this.readPool = new ArrayBlockingQueue<>(READ_POOL_SIZE);
            for (int i = 0; i < READ_POOL_SIZE; i++) {
                this.readPool.add(openConnection(true));
            }
        } catch (SQLException e) {
            closeQuietly();
            throw new IllegalStateException("初始化 SQLite 失败: " + this.dbPath, e);
        }
        log.info("SQLite WAL 数据库已就绪 path={} readPool={}", this.dbPath, READ_POOL_SIZE);
    }

    public Path dbPath() {
        return dbPath;
    }

    public boolean isClosed() {
        return closed.get();
    }

    /** 在只读连接池中执行查询，与写入完全并发（WAL 模式）。 */
    public <T> T read(SqlFunction<Connection, T> action) {
        ensureOpen();
        Connection conn;
        try {
            conn = readPool.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 SQLite 读连接被中断", e);
        }
        try {
            ensureOpen();
            return action.apply(conn);
        } catch (SQLException e) {
            throw new SqliteException("SQLite 读取失败: " + e.getMessage(), e);
        } finally {
            if (closed.get()) {
                closeConnection(conn);
            } else {
                readPool.offer(conn);
            }
        }
    }

    /** 执行单条自动提交写操作（串行写锁保护）。 */
    public <T> T write(SqlFunction<Connection, T> action) {
        writeLock.lock();
        try {
            ensureOpen();
            return action.apply(writeConnection);
        } catch (SQLException e) {
            throw new SqliteException("SQLite 写入失败: " + e.getMessage(), e);
        } finally {
            writeLock.unlock();
        }
    }

    /** 在 BEGIN IMMEDIATE 显式事务内执行多条或批量写操作，保证原子性与高吞吐。 */
    public <T> T writeTransaction(SqlFunction<Connection, T> action) {
        writeLock.lock();
        try {
            ensureOpen();
            try (Statement st = writeConnection.createStatement()) {
                st.execute("BEGIN IMMEDIATE");
            }
            try {
                T result = action.apply(writeConnection);
                try (Statement st = writeConnection.createStatement()) {
                    st.execute("COMMIT");
                }
                return result;
            } catch (Throwable t) {
                try (Statement st = writeConnection.createStatement()) {
                    st.execute("ROLLBACK");
                } catch (SQLException rollbackEx) {
                    t.addSuppressed(rollbackEx);
                }
                if (t instanceof SQLException sqlEx) {
                    throw new SqliteException("SQLite 事务失败: " + sqlEx.getMessage(), sqlEx);
                }
                if (t instanceof RuntimeException rt) {
                    throw rt;
                }
                throw new IllegalStateException("SQLite 事务异常", t);
            }
        } catch (SQLException e) {
            throw new SqliteException("SQLite 开启事务失败: " + e.getMessage(), e);
        } finally {
            writeLock.unlock();
        }
    }

    @PreDestroy
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        // 先释放读连接，确保 WAL checkpoint 可以完整回收。
        Connection conn;
        while ((conn = readPool.poll()) != null) {
            closeConnection(conn);
        }
        writeLock.lock();
        try {
            if (writeConnection != null) {
                try (Statement st = writeConnection.createStatement()) {
                    st.execute("PRAGMA wal_checkpoint(TRUNCATE)");
                } catch (SQLException e) {
                    log.debug("关闭前 WAL checkpoint 跳过: {}", e.getMessage());
                }
                closeConnection(writeConnection);
            }
        } finally {
            writeLock.unlock();
        }
        log.info("SQLite 数据库已关闭 path={}", dbPath);
    }

    private Connection openConnection(boolean readOnly) throws SQLException {
        Connection conn = DriverManager.getConnection(jdbcUrl);
        conn.setAutoCommit(true);
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA journal_mode = WAL");
            st.execute("PRAGMA synchronous = NORMAL");
            st.execute("PRAGMA busy_timeout = 5000");
            st.execute("PRAGMA temp_store = MEMORY");
            st.execute("PRAGMA cache_size = -8192");
            st.execute("PRAGMA foreign_keys = ON");
            if (readOnly) {
                st.execute("PRAGMA query_only = ON");
            }
        }
        return conn;
    }

    private void initSchema(Connection conn) throws SQLException {
        String[] statements = {
            """
            CREATE TABLE IF NOT EXISTS agent_states (
                user_id     TEXT NOT NULL,
                session_id  TEXT NOT NULL,
                state_key   TEXT NOT NULL,
                is_list     INTEGER NOT NULL DEFAULT 0,
                payload     TEXT NOT NULL,
                version     INTEGER NOT NULL DEFAULT 1,
                updated_at  INTEGER NOT NULL,
                PRIMARY KEY (user_id, session_id, state_key, is_list)
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_agent_states_user_session ON agent_states (user_id, session_id)",
            """
            CREATE TABLE IF NOT EXISTS scheduled_tasks (
                task_id     TEXT PRIMARY KEY,
                bot_id      TEXT NOT NULL,
                cron        TEXT NOT NULL,
                zone_id     TEXT NOT NULL,
                instruction TEXT NOT NULL,
                chat_id     TEXT NOT NULL,
                enabled     INTEGER NOT NULL DEFAULT 1,
                updated_at  INTEGER NOT NULL
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_scheduled_tasks_bot_chat ON scheduled_tasks (bot_id, chat_id, enabled)",
            """
            CREATE TABLE IF NOT EXISTS agent_events (
                id                INTEGER PRIMARY KEY AUTOINCREMENT,
                event_id          TEXT NOT NULL,
                ts_epoch_ms       INTEGER NOT NULL,
                ts_text           TEXT NOT NULL,
                event_type        TEXT NOT NULL,
                trace_id          TEXT NOT NULL,
                message_id        TEXT NOT NULL,
                session_id        TEXT NOT NULL,
                parent_session_id TEXT NOT NULL,
                status            TEXT,
                name              TEXT,
                tool_call_id      TEXT,
                summary           TEXT,
                payload_json      TEXT NOT NULL
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_agent_events_trace ON agent_events (trace_id, id)",
            "CREATE INDEX IF NOT EXISTS idx_agent_events_session ON agent_events (session_id, id)",
            "CREATE INDEX IF NOT EXISTS idx_agent_events_parent_session ON agent_events (parent_session_id, id)",
            "CREATE INDEX IF NOT EXISTS idx_agent_events_ts ON agent_events (ts_epoch_ms)",
            """
            CREATE TABLE IF NOT EXISTS feishu_dedup (
                message_id    TEXT PRIMARY KEY,
                chat_id       TEXT NOT NULL,
                first_seen_ms INTEGER NOT NULL
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_feishu_dedup_seen ON feishu_dedup (first_seen_ms)",
            """
            CREATE TABLE IF NOT EXISTS memory_evolution_queue (
                trace_id     TEXT PRIMARY KEY,
                bot_id       TEXT NOT NULL,
                chat_id      TEXT NOT NULL,
                question     TEXT NOT NULL,
                reply        TEXT NOT NULL,
                completed_at INTEGER NOT NULL
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_memory_queue_chat ON memory_evolution_queue (bot_id, chat_id, completed_at)",
            """
            CREATE TABLE IF NOT EXISTS reminder_deliveries (
                day_slot   TEXT PRIMARY KEY,
                label      TEXT NOT NULL,
                message_id TEXT NOT NULL,
                chat_id    TEXT NOT NULL,
                day        TEXT NOT NULL,
                kind       TEXT NOT NULL,
                sent_at    INTEGER NOT NULL
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_reminder_deliveries_msg ON reminder_deliveries (message_id, chat_id, day)",
            """
            CREATE TABLE IF NOT EXISTS reminder_controls (
                event_key  TEXT PRIMARY KEY,
                chat_id    TEXT NOT NULL,
                day        TEXT NOT NULL,
                mode       TEXT NOT NULL,
                label      TEXT NOT NULL,
                detail     TEXT,
                created_at INTEGER NOT NULL
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_reminder_controls_day ON reminder_controls (chat_id, day, created_at)",
            """
            CREATE TABLE IF NOT EXISTS reminder_snapshots (
                day_chat      TEXT PRIMARY KEY,
                snapshot_json TEXT NOT NULL,
                updated_at    INTEGER NOT NULL
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS reminder_triggers (
                trigger_key   TEXT PRIMARY KEY,
                category      TEXT NOT NULL,
                first_seen_at INTEGER NOT NULL
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS reminder_item_states (
                chat_day_scope   TEXT PRIMARY KEY,
                chat_id          TEXT NOT NULL,
                day              TEXT NOT NULL,
                scope            TEXT NOT NULL,
                mode             TEXT NOT NULL,
                label            TEXT NOT NULL,
                filled_amount    TEXT,
                filled_unit      TEXT,
                remaining_amount TEXT,
                remaining_unit   TEXT,
                fill_price       TEXT,
                updated_at       INTEGER NOT NULL
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_reminder_item_states_day ON reminder_item_states (chat_id, day)",
            """
            CREATE TABLE IF NOT EXISTS study_jobs (
                job_id             TEXT PRIMARY KEY,
                message_id         TEXT NOT NULL UNIQUE,
                chat_id            TEXT NOT NULL,
                owner_open_id      TEXT NOT NULL,
                idea               TEXT NOT NULL,
                status             TEXT NOT NULL,
                lease_epoch        INTEGER NOT NULL DEFAULT 0,
                lease_owner        TEXT,
                lease_until_ms     INTEGER NOT NULL DEFAULT 0,
                run_attempts       INTEGER NOT NULL DEFAULT 0,
                max_run_attempts   INTEGER NOT NULL DEFAULT 3,
                send_attempts      INTEGER NOT NULL DEFAULT 0,
                max_send_attempts  INTEGER NOT NULL DEFAULT 5,
                next_run_at_ms     INTEGER NOT NULL,
                result_model       TEXT,
                result_text        TEXT,
                delivery_uuid      TEXT NOT NULL,
                user_notice        TEXT,
                last_error_code    TEXT,
                created_at_ms      INTEGER NOT NULL,
                updated_at_ms      INTEGER NOT NULL,
                finished_at_ms     INTEGER
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_study_jobs_poll ON study_jobs (status, next_run_at_ms, lease_until_ms)",
            "CREATE INDEX IF NOT EXISTS idx_study_jobs_chat_recent ON study_jobs (chat_id, owner_open_id, created_at_ms DESC)"
        };
        try (Statement st = conn.createStatement()) {
            for (String ddl : statements) {
                st.execute(ddl);
            }
        }
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("SQLite 数据库已关闭: " + dbPath);
        }
    }

    private void closeQuietly() {
        if (readPool != null) {
            Connection c;
            while ((c = readPool.poll()) != null) {
                closeConnection(c);
            }
        }
        closeConnection(writeConnection);
    }

    private static void closeConnection(Connection conn) {
        if (conn == null) return;
        try {
            conn.close();
        } catch (SQLException ignored) {
        }
    }

    private static Path resolvePath(String configured) {
        Path path = Path.of(configured);
        return path.isAbsolute() ? path : ProjectPaths.home().resolve(path);
    }

    @FunctionalInterface
    public interface SqlFunction<C, R> {
        R apply(C conn) throws SQLException;
    }

    public static final class SqliteException extends RuntimeException {
        public SqliteException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
