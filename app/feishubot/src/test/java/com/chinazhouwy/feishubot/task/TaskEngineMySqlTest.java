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
    @Import(TaskJobService.class)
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
    }

    @Test
    void 异worker过期后接管() {
        String id = submit("t", null);
        TaskJob old = service.getTask("w1");
        assertThat(old).isNotNull();
        expireLease(id);
        assertThat(service.renew(old)).isFalse();
        assertThat(service.finish(old, TaskHandler.TaskResult.FAILED)).isFalse();
        TaskJob next = service.getTask("w2");
        assertThat(next).isNotNull();
        assertThat(next.id()).isEqualTo(id);
        assertThat(next.workerId()).isEqualTo("w2");
        assertThat(next.fencingToken()).isEqualTo(old.fencingToken() + 1);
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
    void 提交参数校验() {
        assertThatThrownBy(() -> service.submit("t", "p", 0, null))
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
        TaskEngine engine = new TaskEngine(service, List.of(handler), 1, 1, 10, 1000L, 30000L, "w-it");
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
        TaskJobService configured = new TaskJobService(mapper, 30000L, 1000L, 7);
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
