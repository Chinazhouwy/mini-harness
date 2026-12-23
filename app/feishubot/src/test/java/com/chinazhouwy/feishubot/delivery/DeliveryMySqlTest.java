package com.chinazhouwy.feishubot.delivery;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.annotation.MapperScan;
import org.apache.ibatis.annotations.Mapper;
import org.springframework.core.io.ClassPathResource;

import org.springframework.transaction.support.TransactionSynchronizationManager;

import static com.chinazhouwy.feishubot.delivery.DeliveryStatus.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("live")
@SpringJUnitConfig(DeliveryMySqlTest.TestConfig.class)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class DeliveryMySqlTest {

    @Configuration
    @EnableTransactionManagement
    @Import(DeliveryService.class)
    @MapperScan(basePackageClasses = DeliveryService.class, annotationClass = Mapper.class)
    static class TestConfig {
        @Bean
        DataSource dataSource() {
            String url = System.getenv("DELIVERY_TEST_URL");
            String user = System.getenv("DELIVERY_TEST_USER");
            String password = System.getenv("DELIVERY_TEST_PASSWORD");
            if (url == null || !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/delivery_test([?].*)?")) {
                throw new IllegalStateException("DELIVERY_TEST_URL must be jdbc:mysql://127.0.0.1:port/delivery_test?...");
            }
            return new DriverManagerDataSource(url, user, password);
        }

        @Bean
        SqlSessionFactory sqlSessionFactory(DataSource ds) throws Exception {
            SqlSessionFactoryBean b = new SqlSessionFactoryBean();
            b.setDataSource(ds);
            return b.getObject();
        }

        @Bean
        PlatformTransactionManager txManager(DataSource ds) {
            return new DataSourceTransactionManager(ds);
        }

        @Bean
        JdbcTemplate jdbc(DataSource ds) {
            return new JdbcTemplate(ds);
        }
    }

    @Autowired DeliveryService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;

    private static final DeliveryResult OK = new DeliveryResult(SUCCESS, "receipt", null);
    private static final DeliveryResult UNCONFIRMED = new DeliveryResult(PENDING, null, null);
    private static final DeliveryResult REJECTED = new DeliveryResult(RETRYABLE, null, "未受理");

    private final String businessId = UUID.randomUUID().toString();
    private final DeliveryClient client = mock(DeliveryClient.class);

    @BeforeAll
    static void initSchema(@Autowired DataSource ds) {
        new ResourceDatabasePopulator(new ClassPathResource("delivery/schema.sql")).execute(ds);
    }

    @BeforeEach
    void setUp() {
        when(client.channel()).thenReturn("sms");
    }

    private DeliveryResult execute() {
        return service.execute(businessId, 10, "NOTIFY", "p", client);
    }

    private String requestId() {
        return jdbc.queryForObject("SELECT request_id FROM delivery_records WHERE business_id=? AND step_no=10",
                String.class, businessId);
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM delivery_records WHERE business_id = ?", businessId);
    }

    private String storedStatus() {
        return jdbc.queryForObject("SELECT status FROM delivery_records WHERE business_id = ? AND step_no=10", String.class, businessId);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void concurrentCallsSendOnlyOncePerAttempt(int attempt) throws Exception {
        if (attempt == 2) {
            when(client.send(anyString(), eq("p"))).thenReturn(REJECTED, OK);
            assertEquals(RETRYABLE, execute().status());
        } else {
            when(client.send(anyString(), eq("p"))).thenReturn(OK);
        }
        when(client.query(anyString())).thenReturn(UNCONFIRMED);
        CyclicBarrier barrier = new CyclicBarrier(5);
        try (var pool = Executors.newFixedThreadPool(5)) {
            List<Future<DeliveryStatus>> futures = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return execute().status();
                }));
            }
            for (var f : futures) {
                DeliveryStatus result = f.get(10, TimeUnit.SECONDS);
                assertTrue(result == PENDING || result == SUCCESS);
            }
        }
        verify(client, times(attempt)).send(requestId(), "p");
        assertEquals("SUCCESS", storedStatus());
        assertEquals(attempt, jdbc.queryForObject("SELECT attempts FROM delivery_records WHERE business_id=?", Integer.class, businessId));
    }

    @Test
    void committedBeforeSendAndIndependentOfCallerRollback() throws Exception {
        when(client.send(anyString(), eq("p"))).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals("PENDING", storedStatus());
            return OK;
        });
        new TransactionTemplate(txManager).executeWithoutResult(tx -> {
            assertEquals(SUCCESS, execute().status());
            tx.setRollbackOnly();
        });
        assertEquals("SUCCESS", storedStatus());
    }

    @Test
    void repeatedSuccessNoResendAndMismatchThrows() throws Exception {
        when(client.send(anyString(), eq("p"))).thenReturn(OK);
        assertEquals(SUCCESS, execute().status());
        assertEquals(SUCCESS, execute().status());
        verify(client).send(requestId(), "p");
        assertThrows(IllegalArgumentException.class, () -> service.execute(businessId, 10, "NOTIFY", "other", client));
        assertThrows(IllegalArgumentException.class, () -> service.execute(businessId, 10, "PAY", "p", client));
        when(client.channel()).thenReturn("email");
        assertThrows(IllegalArgumentException.class, this::execute);
    }

    @Test
    void timeoutThenQuerySuccess() throws Exception {
        when(client.send(anyString(), eq("p"))).thenThrow(new IOException("timeout"));
        when(client.query(anyString())).thenReturn(OK);
        assertEquals(SUCCESS, execute().status());
        verify(client).send(requestId(), "p");
        verify(client).query(requestId());
    }

    @Test
    void queryIOExceptionPendingNextOnlyQueries() throws Exception {
        when(client.send(anyString(), eq("p"))).thenThrow(new IOException("send"));
        when(client.query(anyString())).thenThrow(new IOException("query")).thenReturn(UNCONFIRMED, OK);
        DeliveryResult first = execute();
        assertEquals(PENDING, first.status());
        assertTrue(first.lastError().contains("IOException"));
        assertEquals(first, execute());
        assertEquals(OK, execute());
        assertEquals(OK, execute());
        verify(client).send(requestId(), "p");
        verify(client, times(3)).query(requestId());
    }

    @Test
    void unsupportedQueryRequiresManualReview() throws Exception {
        when(client.send(anyString(), eq("p"))).thenThrow(new IOException("send"));
        when(client.query(anyString())).thenCallRealMethod();
        assertEquals(MANUAL, execute().status());
        assertEquals(MANUAL, execute().status());
        verify(client).send(requestId(), "p");
    }

    @Test
    void explicitUnacceptedBecomesRetryableNextSucceeds() throws Exception {
        when(client.send(anyString(), eq("p"))).thenReturn(UNCONFIRMED, OK);
        when(client.query(anyString())).thenReturn(REJECTED);
        assertEquals(REJECTED, execute());
        verify(client).send(requestId(), "p");
        assertEquals(OK, execute());
        assertEquals(OK, execute());
        verify(client, times(2)).send(requestId(), "p");
    }

    @Test
    void nextExecuteQueriesAfterInterruptedSend() throws Exception {
        when(client.send(anyString(), eq("p"))).thenThrow(new RuntimeException("boom"));
        assertThrows(RuntimeException.class, () -> execute().status());
        assertEquals("PENDING", storedStatus());
        when(client.query(anyString())).thenReturn(OK);
        assertEquals(SUCCESS, execute().status());
        verify(client).send(requestId(), "p");
        verify(client).query(requestId());
    }

    @Test
    void concurrentManualReviewCannotHideSendSuccess() throws Exception {
        when(client.query(anyString())).thenCallRealMethod();
        when(client.send(anyString(), eq("p"))).thenAnswer(call -> {
            // 模拟发送还没返回时，另一台机器先查询了同一步骤。
            assertEquals(MANUAL, execute().status());
            return OK;
        });
        assertEquals(OK, execute());
        assertEquals("SUCCESS", storedStatus());
        verify(client).send(requestId(), "p");
    }

    @Test
    void lateQueryCannotOverwriteANewerPendingAttempt() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(client.send(anyString(), eq("p"))).thenReturn(UNCONFIRMED);
        when(client.query(anyString())).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return new DeliveryResult(FAILED, null, "旧请求失败");
        }).thenReturn(REJECTED, UNCONFIRMED, UNCONFIRMED);
        try (var pool = Executors.newSingleThreadExecutor()) {
            Future<DeliveryStatus> slow = pool.submit(() -> execute().status());
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(RETRYABLE, execute().status());
                assertEquals(PENDING, execute().status());
            } finally {
                release.countDown();
            }
            assertEquals(PENDING, slow.get(5, TimeUnit.SECONDS));
        }
        assertEquals("PENDING", storedStatus());
        assertEquals(UNCONFIRMED, execute());
        verify(client, times(2)).send(requestId(), "p");
    }

    @Test
    void replayUsesSavedResponseAndCreatesNextStepOnlyWhenReached() throws Exception {
        var order = new DeliveryResult(SUCCESS, "order-123", null);
        when(client.send(anyString(), eq("cart"))).thenReturn(order);
        when(client.send(anyString(), eq("order-123"))).thenReturn(OK);

        assertEquals(order, service.execute(businessId, 10, "CREATE", "cart", client));
        String originalId = requestId();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM delivery_records WHERE business_id=?",
                Integer.class, businessId));

        DeliveryResult replay = service.execute(businessId, 10, "CREATE", "cart", client);
        assertEquals(order, replay);
        assertEquals(OK, service.execute(businessId, 20, "PAY", replay.responseResult(), client));
        assertEquals(OK, service.execute(businessId, 20, "PAY", replay.responseResult(), client));
        assertEquals(originalId, requestId());
        verify(client).send(originalId, "cart");
        verify(client).send(anyString(), eq("order-123"));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(DISTINCT request_id) FROM delivery_records WHERE business_id=?",
                Integer.class, businessId));
    }

    @Test
    void sameActionOnDifferentStepsIsIndependent() throws Exception {
        when(client.send(anyString(), eq("p"))).thenReturn(OK, new DeliveryResult(FAILED, null, "拒绝"));
        assertEquals(OK, execute());
        var failed = service.execute(businessId, 20, "NOTIFY", "p", client);
        assertEquals(FAILED, failed.status());
        assertEquals("拒绝", failed.lastError());
        assertEquals(failed, service.execute(businessId, 20, "NOTIFY", "p", client));
        assertEquals(OK, execute());
        verify(client, times(2)).send(anyString(), eq("p"));
    }

    @Test
    void differentBusinessesCanReuseTheSameStepNumber() throws Exception {
        String other = UUID.randomUUID().toString();
        when(client.send(anyString(), eq("p"))).thenReturn(OK, new DeliveryResult(SUCCESS, "other", null));
        try {
            assertEquals(OK, execute());
            assertEquals("other", service.execute(other, 10, "NOTIFY", "p", client).responseResult());
            assertEquals(OK, execute());
            verify(client, times(2)).send(anyString(), eq("p"));
        } finally {
            jdbc.update("DELETE FROM delivery_records WHERE business_id = ?", other);
        }
    }

    @Test
    void longChannelErrorSurvivesReplayWithoutSplittingUnicode() throws Exception {
        String error = "错".repeat(999) + "🚫尾";
        when(client.send(anyString(), eq("p"))).thenReturn(new DeliveryResult(FAILED, "code=400", error));
        DeliveryResult result = execute();
        assertEquals("错".repeat(999) + "🚫", result.lastError());
        assertEquals(result, execute());
        verify(client).send(requestId(), "p");
    }
}
