package com.chinazhouwy.feishubot.task;

import org.apache.ibatis.annotations.Mapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("live")
@SpringJUnitConfig(classes = TaskEngineMySqlTest.TestConfig.class)
class TaskEngineMySqlTest {

    private static final Pattern URL_PATTERN =
            Pattern.compile("^jdbc:mysql://[^/\\s]+:\\d+/scheduler_test(?:\\?\\S+)?$");

    @Configuration
    @EnableTransactionManagement
    @Import({TaskJobService.class, TaskPlanService.class})
    @MapperScan(basePackages = "com.chinazhouwy.feishubot.task", annotationClass = Mapper.class)
    static class TestConfig {

        @Bean
        DataSource dataSource() {
            String url = System.getenv("SCHEDULER_TEST_URL");
            if (url == null || url.isBlank()) {
                throw new IllegalStateException("缺少 SCHEDULER_TEST_URL");
            }
            if (!URL_PATTERN.matcher(url).matches()) {
                throw new IllegalStateException("SCHEDULER_TEST_URL 必须为 jdbc:mysql://host:port/scheduler_test 格式");
            }
            return new DriverManagerDataSource(url,
                    System.getenv("SCHEDULER_TEST_USER"),
                    System.getenv("SCHEDULER_TEST_PASSWORD"));
        }

        @Bean
        SqlSessionFactoryBean sqlSessionFactory(DataSource ds) {
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(ds);
            return factory;
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource ds) {
            return new JdbcTemplate(ds);
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource ds) {
            return new DataSourceTransactionManager(ds);
        }
    }

    @Autowired TaskJobMapper mapper;
    @Autowired TaskJobService service;
    @Autowired TaskPlanService plans;
    @Autowired JdbcTemplate jdbc;

    @BeforeAll
    static void ddl(@Autowired DataSource ds) {
        new ResourceDatabasePopulator(new ClassPathResource("task/schema.sql")).execute(ds);
    }

    private final List<String> created = new ArrayList<>();

    @AfterEach
    void clean() {
        for (String id : created) {
            jdbc.update("DELETE FROM task_jobs WHERE id = ?", id);
        }
    }

    private String submit(String type, Integer max) {
        String id = service.submit(type, "p", max, null);
        created.add(id);
        return id;
    }

    private void expireLease(String id) {
        jdbc.update("UPDATE task_jobs SET lease_expires_time = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND WHERE id = ?", id);
    }

    private void expireNext(String id) {
        jdbc.update("UPDATE task_jobs SET next_execute_time = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND WHERE id = ?", id);
    }

    @Test
    void 默认次数与毫秒单位验证() {
        String id = submit("t", null);
        assertThat(jdbc.queryForObject("SELECT max_execute_count FROM task_jobs WHERE id = ?", Integer.class, id))
                .isEqualTo(3);
        TaskJob job = service.getTask("w1");
        assertThat(job).isNotNull();
        assertThat(job.id()).isEqualTo(id);
        assertThat(job.executeCount()).isEqualTo(1);
        Long micros = jdbc.queryForObject(
                "SELECT TIMESTAMPDIFF(MICROSECOND, updated_time, lease_expires_time) FROM task_jobs WHERE id = ?",
                Long.class, id);
        assertThat(micros).isEqualTo(30_000_000L);
    }

    @Test
    void 五并发屏障抢同一任务且归属唯一() throws Exception {
        String id = submit("t", null);
        int n = 5;
        CyclicBarrier barrier = new CyclicBarrier(n);
        List<TaskJob> claimed = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(n)) {
            List<Future<TaskJob>> fs = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                String worker = "w" + i;
                fs.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return service.getTask(worker);
                }));
            }
            for (Future<TaskJob> f : fs) {
                TaskJob job = f.get(15, TimeUnit.SECONDS);
                if (job != null && id.equals(job.id())) {
                    claimed.add(job);
                }
            }
        }
        assertThat(claimed).hasSize(1);
        TaskJob winner = claimed.get(0);
        assertThat(jdbc.queryForObject("SELECT worker_id FROM task_jobs WHERE id = ?", String.class, id))
                .isEqualTo(winner.workerId());
        assertThat(jdbc.queryForObject("SELECT status FROM task_jobs WHERE id = ?", String.class, id))
                .isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT fencing_token FROM task_jobs WHERE id = ?", Long.class, id))
                .isEqualTo(1L);
        assertThat(winner.id()).isEqualTo(id);
    }

    @Test
    void 每天上海九点的计划并发补跑只生成一次() throws Exception {
        String type = "notice-" + java.util.UUID.randomUUID();
        String id = plans.create(type, "p", 2, "0 0 9 * * *", "Asia/Shanghai");
        try {
            assertThat(jdbc.queryForObject("SELECT TIME(next_time) FROM task_plans WHERE id = ?", String.class, id))
                    .startsWith("01:00:00");
            jdbc.update("UPDATE task_plans SET next_time = next_time - INTERVAL 3 DAY WHERE id = ?", id);
            var start = new CyclicBarrier(2);
            try (var pool = Executors.newSingleThreadExecutor()) {
                var other = pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    plans.generate(10, 0);
                    return null;
                });
                start.await(5, TimeUnit.SECONDS);
                plans.generate(10, 0);
                other.get(10, TimeUnit.SECONDS);
            }
            assertThat(jdbc.queryForList("SELECT max_execute_count FROM task_jobs WHERE task_type = ?", Integer.class, type))
                    .containsExactly(2);
            assertThat(jdbc.queryForObject("SELECT next_time > UTC_TIMESTAMP(3) FROM task_plans WHERE id = ?",
                    Boolean.class, id)).isTrue();
        } finally {
            jdbc.update("DELETE FROM task_plans WHERE id = ?", id);
            jdbc.update("DELETE FROM task_jobs WHERE task_type = ?", type);
        }
    }

    @Test
    void 两台执行机批量领取互不重复() throws Exception {
        for (int i = 0; i < 8; i++) submit("t", null);
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return service.getTasks("A", 4);
            });
            start.await(5, TimeUnit.SECONDS);
            var batch = new ArrayList<>(service.getTasks("B", 4));
            assertThat(batch).hasSize(4);
            batch.addAll(first.get(10, TimeUnit.SECONDS));
            assertThat(batch).extracting(TaskJob::id).containsExactlyInAnyOrderElementsOf(created);
        }
    }

    @Test
    void 连续预留不超过一百条且到期后整批领取和续租() {
        String type = "batch-" + java.util.UUID.randomUUID();
        try {
            jdbc.update("""
                    INSERT INTO task_jobs (id, task_type, next_execute_time, created_time, updated_time)
                    WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 101)
                    SELECT UUID(), ?, UTC_TIMESTAMP(3) + INTERVAL 20 SECOND, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3) FROM seq
                    """, type);
            service.prefetch("A", 100, 30000);
            service.prefetch("A", 100, 30000);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM task_jobs WHERE task_type = ? AND worker_id = 'A'",
                    Integer.class, type)).isEqualTo(100);
            jdbc.update("UPDATE task_jobs SET next_execute_time = UTC_TIMESTAMP(3) WHERE task_type = ?", type);
            assertThat(service.getTasks("B", 100)).hasSize(1);
            List<TaskJob> batch = service.getTasks("A", 100);
            assertThat(batch).hasSize(100).extracting(TaskJob::id).doesNotHaveDuplicates();

            jdbc.update("UPDATE task_jobs SET lease_expires_time = UTC_TIMESTAMP(3) + INTERVAL 10 SECOND WHERE task_type = ?", type);
            assertThat(service.renewBatch(batch)).isEmpty();
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM task_jobs WHERE task_type = ?
                      AND lease_expires_time > UTC_TIMESTAMP(3) + INTERVAL 15 SECOND
                    """, Integer.class, type)).isEqualTo(100);
        } finally {
            jdbc.update("DELETE FROM task_jobs WHERE task_type = ?", type);
        }
    }

    @Test
    void 提前预留不占执行次数且机器失联后可接管() {
        String id = submit("t", null);
        jdbc.update("UPDATE task_jobs SET next_execute_time = UTC_TIMESTAMP(3) + INTERVAL 20 SECOND WHERE id = ?", id);
        assertThat(service.prefetch("A", 1, 30000)).isPositive();
        assertThat(service.getTasks("A", 1)).isEmpty();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM task_jobs WHERE id = ? AND status = 'WAITING' AND worker_id = 'A'
                AND execute_count = 0 AND fencing_token = 0 AND execution_deadline IS NULL
                """, Integer.class, id)).isOne();

        expireNext(id);
        assertThat(service.getTasks("B", 1)).isEmpty();
        expireLease(id);
        TaskJob job = service.getTask("B");
        assertThat(job.id()).isEqualTo(id);
        assertThat(job.executeCount()).isOne();
        assertThat(service.getTasks("A", 1)).isEmpty();
    }

    @Test
    void 一次轮询生成并预留计划任务后到点自动执行() throws Exception {
        String type = "notice-" + java.util.UUID.randomUUID();
        String plan = plans.create(type, "p", 3, "0 0 9 * * *", "Asia/Shanghai");
        var due = new java.util.concurrent.CompletableFuture<Boolean>();
        TaskHandler handler = new TaskHandler() {
            public String taskType() { return type; }
            public TaskResult handle(TaskJob job) {
                due.complete(jdbc.queryForObject(
                        "SELECT next_execute_time <= UTC_TIMESTAMP(3) FROM task_jobs WHERE id = ?", Boolean.class, job.id()));
                return TaskResult.SUCCESS;
            }
        };
        var engine = new TaskEngine(service, List.of(handler), 1, 10, 10, 1000, 30000, "A", plans, 30000);
        try {
            jdbc.update("UPDATE task_plans SET next_time = UTC_TIMESTAMP(3) + INTERVAL 2 SECOND WHERE id = ?", plan);
            engine.poll();
            String id = jdbc.queryForObject("SELECT id FROM task_jobs WHERE task_type = ?", String.class, type);
            assertThat(jdbc.queryForObject("SELECT worker_id FROM task_jobs WHERE id = ? AND status = 'WAITING'",
                    String.class, id)).isEqualTo("A");
            assertThat(due.get(6, TimeUnit.SECONDS)).isTrue();
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                    assertThat(jdbc.queryForObject("SELECT status FROM task_jobs WHERE id = ?", String.class, id))
                            .isEqualTo("SUCCESS"));
        } finally {
            engine.shutdown();
            jdbc.update("DELETE FROM task_plans WHERE id = ?", plan);
            jdbc.update("DELETE FROM task_jobs WHERE task_type = ?", type);
        }
    }

    @Test
    void 同一worker过期后接管且旧任期回写被拒() {
        String id = submit("t", null);
        TaskJob old = service.getTask("w1");
        assertThat(old).isNotNull();
        assertThat(old.id()).isEqualTo(id);
        expireLease(id);
        assertThat(service.renew(old)).isFalse();
        assertThat(service.finish(old, TaskHandler.TaskResult.SUCCESS)).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM task_jobs WHERE id = ?", String.class, id))
                .isEqualTo("RUNNING");
        TaskJob next = service.getTask("w1");
        assertThat(next).isNotNull();
        assertThat(next.id()).isEqualTo(id);
        assertThat(next.fencingToken()).isEqualTo(old.fencingToken() + 1);
        assertThat(service.finish(old, TaskHandler.TaskResult.SUCCESS)).isFalse();
        assertThat(service.finish(next, TaskHandler.TaskResult.SUCCESS)).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM task_jobs WHERE id = ?", String.class, id))
                .isEqualTo("SUCCESS");
        assertThat(jdbc.queryForObject("SELECT worker_id FROM task_jobs WHERE id = ?", String.class, id)).isNull();
        assertThat(jdbc.queryForObject("SELECT lease_expires_time FROM task_jobs WHERE id = ?", Object.class, id)).isNull();
        assertThat(jdbc.queryForObject("SELECT execution_deadline FROM task_jobs WHERE id = ?", Object.class, id)).isNull();
    }

    @Test
    void 异worker过期后接管并重置执行截止时间() {
        String id = submit("t", null);
        TaskJob old = service.getTask("w1");
        assertThat(old).isNotNull();
        jdbc.update("""
                UPDATE task_jobs SET lease_expires_time = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND,
                                     execution_deadline = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND
                WHERE id = ?
                """, id);
        assertThat(service.renew(old)).isFalse();
        assertThat(service.finish(old, TaskHandler.TaskResult.FAILED)).isFalse();
        TaskJob next = service.getTask("w2");
        assertThat(next).isNotNull();
        assertThat(next.id()).isEqualTo(id);
        assertThat(next.workerId()).isEqualTo("w2");
        assertThat(next.fencingToken()).isEqualTo(old.fencingToken() + 1);
        assertThat(jdbc.queryForObject(
                "SELECT TIMESTAMPDIFF(MICROSECOND, updated_time, execution_deadline) FROM task_jobs WHERE id = ?",
                Long.class, id)).isEqualTo(300_000_000L);
        assertThat(service.renew(old)).isFalse();
        assertThat(service.finish(old, TaskHandler.TaskResult.RETRY)).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM task_jobs WHERE id = ?", String.class, id))
                .isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT worker_id FROM task_jobs WHERE id = ?", String.class, id))
                .isEqualTo("w2");
    }

    @Test
    void 重试回到WAITING且耗尽交由扫描() {
        String id = submit("t", 2);
        TaskJob first = service.getTask("w1");
        assertThat(first).isNotNull();
        assertThat(service.finish(first, TaskHandler.TaskResult.RETRY)).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM task_jobs WHERE id = ?", String.class, id)).isEqualTo("WAITING");
        assertThat(jdbc.queryForObject("SELECT execute_count FROM task_jobs WHERE id = ?", Integer.class, id)).isEqualTo(1);
        expireNext(id);
        TaskJob second = service.getTask("w1");
        assertThat(second).isNotNull();
        assertThat(second.executeCount()).isEqualTo(2);
        assertThat(service.finish(second, TaskHandler.TaskResult.RETRY)).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM task_jobs WHERE id = ?", String.class, id)).isEqualTo("WAITING");
        expireNext(id);
        int n = service.failExhausted(100);
        assertThat(n).isPositive();
        assertThat(jdbc.queryForObject("SELECT status FROM task_jobs WHERE id = ?", String.class, id)).isEqualTo("FAILED");
    }

    @Test
    void 耗尽扫描不误伤有效运行任务() {
        String id = submit("t", 1);
        TaskJob job = service.getTask("w1");
        assertThat(job).isNotNull();
        service.failExhausted(100);
        assertThat(jdbc.queryForObject("SELECT status FROM task_jobs WHERE id = ?", String.class, id)).isEqualTo("RUNNING");
        expireLease(id);
        service.failExhausted(100);
        assertThat(jdbc.queryForObject("SELECT status FROM task_jobs WHERE id = ?", String.class, id)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT execution_deadline FROM task_jobs WHERE id = ?", Object.class, id)).isNull();
    }

    @Test
    void 续租延长租约且需匹配任期() {
        String id = submit("t", null);
        TaskJob job = service.getTask("w1");
        assertThat(job).isNotNull();
        jdbc.update("UPDATE task_jobs SET lease_expires_time = UTC_TIMESTAMP(3) + INTERVAL 5 SECOND WHERE id = ?", id);
        long before = jdbc.queryForObject(
                "SELECT UNIX_TIMESTAMP(lease_expires_time) * 1000 FROM task_jobs WHERE id = ?", Long.class, id);
        assertThat(service.renew(job)).isTrue();
        long after = jdbc.queryForObject(
                "SELECT UNIX_TIMESTAMP(lease_expires_time) * 1000 FROM task_jobs WHERE id = ?", Long.class, id);
        assertThat(after).isGreaterThan(before);
        TaskJob stale = new TaskJob(job.id(), job.taskType(), job.taskParams(), job.workerId(),
                job.fencingToken() - 1, job.executeCount());
        assertThat(service.renew(stale)).isFalse();
    }

    @Test
    void 同一批续租只返回失效的任期() {
        assertThat(service.renewBatch(List.of())).isEmpty();
        String id = submit("t", null);
        TaskJob old = service.getTask("A");
        expireLease(id);
        TaskJob current = service.getTask("A");

        submit("t", null);
        TaskJob expired = service.getTask("A");
        expireLease(expired.id());
        jdbc.update("UPDATE task_jobs SET lease_expires_time = UTC_TIMESTAMP(3) + INTERVAL 5 SECOND WHERE id = ?", id);
        assertThat(service.renewBatch(List.of(old, current, expired))).containsExactlyInAnyOrder(old, expired);
        assertThat(jdbc.queryForObject("SELECT lease_expires_time > UTC_TIMESTAMP(3) + INTERVAL 10 SECOND FROM task_jobs WHERE id = ?",
                Boolean.class, id)).isTrue();
        assertThat(service.finish(current, TaskHandler.TaskResult.SUCCESS)).isTrue();
        assertThat(service.renewBatch(List.of(current, expired))).containsExactlyInAnyOrder(current, expired);
    }

    @Test
    void 首次领取和续租都不能超过执行截止时间() {
        TaskJobService capped = new TaskJobService(mapper, 30000L, 20000L, 1000L, 3);
        String id = submit("t", null);
        TaskJob job = capped.getTask("w1");
        assertThat(job).isNotNull();
        assertThat(jdbc.queryForObject(
                "SELECT TIMESTAMPDIFF(MICROSECOND, updated_time, lease_expires_time) FROM task_jobs WHERE id = ?",
                Long.class, id)).isEqualTo(20_000_000L);
        assertThat(jdbc.queryForObject(
                "SELECT TIMESTAMPDIFF(MICROSECOND, updated_time, execution_deadline) FROM task_jobs WHERE id = ?",
                Long.class, id)).isEqualTo(20_000_000L);

        var deadline = jdbc.queryForObject("SELECT execution_deadline FROM task_jobs WHERE id = ?", Object.class, id);
        jdbc.update("UPDATE task_jobs SET lease_expires_time = UTC_TIMESTAMP(3) + INTERVAL 10 SECOND WHERE id = ?", id);
        assertThat(capped.renew(job)).isTrue();
        assertThat(jdbc.queryForObject("SELECT lease_expires_time FROM task_jobs WHERE id = ?", Object.class, id))
                .isEqualTo(deadline);
        assertThat(jdbc.queryForObject("SELECT execution_deadline FROM task_jobs WHERE id = ?", Object.class, id))
                .isEqualTo(deadline);

        jdbc.update("""
                UPDATE task_jobs
                SET lease_expires_time = UTC_TIMESTAMP(3) + INTERVAL 10 SECOND,
                    execution_deadline = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND
                WHERE id = ?
                """, id);
        assertThat(capped.renew(job)).isFalse();
    }

    @Test
    void 提交参数校验() {
        assertThatThrownBy(() -> service.submit("t", "p", 0, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TaskJobService(mapper, 30000L, 0L, 1000L, 3))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 实际引擎阻塞执行且业务不在事务内并可续租回写() throws Exception {
        String id = submit("t", null);
        var inTransaction = new AtomicBoolean();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        TaskHandler handler = new TaskHandler() {
            public String taskType() { return "t"; }
            public TaskResult handle(TaskJob job) throws Exception {
                inTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
                entered.countDown();
                if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("未释放");
                return TaskResult.SUCCESS;
            }
        };
        TaskEngine engine = new TaskEngine(service, List.of(handler), 1, 1, 10, 1000L, 30000L, "w-it", plans, 0);
        try {
            engine.poll();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(inTransaction.get()).isFalse();
            assertThat(jdbc.queryForObject("SELECT status FROM task_jobs WHERE id = ?", String.class, id)).isEqualTo("RUNNING");
            jdbc.update("UPDATE task_jobs SET lease_expires_time = UTC_TIMESTAMP(3) + INTERVAL 5 SECOND WHERE id = ?", id);
            long before = jdbc.queryForObject("SELECT UNIX_TIMESTAMP(lease_expires_time) * 1000 FROM task_jobs WHERE id = ?", Long.class, id);
            engine.heartbeat();
            long after = jdbc.queryForObject("SELECT UNIX_TIMESTAMP(lease_expires_time) * 1000 FROM task_jobs WHERE id = ?", Long.class, id);
            assertThat(after).isGreaterThan(before);
            release.countDown();
            org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT status FROM task_jobs WHERE id = ?", String.class, id)).isEqualTo("SUCCESS"));
        } finally {
            release.countDown();
            engine.shutdown();
        }
    }

    @Test
    void 应用默认与任务覆盖以及未来任务不被领取() {
        TaskJobService configured = new TaskJobService(mapper, 30000L, 300000L, 1000L, 7);
        String defaultId = configured.submit("t", "p", null, null);
        String explicitId = configured.submit("t", "p", 2, null);
        String futureId = configured.submit("t", "p", null, java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(1));
        created.addAll(List.of(defaultId, explicitId, futureId));
        assertThat(jdbc.queryForObject("SELECT max_execute_count FROM task_jobs WHERE id = ?", Integer.class, defaultId)).isEqualTo(7);
        assertThat(jdbc.queryForObject("SELECT max_execute_count FROM task_jobs WHERE id = ?", Integer.class, explicitId)).isEqualTo(2);
        assertThat(List.of(service.getTask("w1").id(), service.getTask("w2").id()))
                .containsExactlyInAnyOrder(defaultId, explicitId);
        assertThat(service.getTask("w3")).isNull();
    }
}
