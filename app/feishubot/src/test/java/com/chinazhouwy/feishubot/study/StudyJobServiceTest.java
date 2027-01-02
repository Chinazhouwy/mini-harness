package com.chinazhouwy.feishubot.study;

import com.chinazhouwy.feishubot.messaging.AppCredentials;
import com.chinazhouwy.feishubot.messaging.FeishuAccessGuard;
import com.chinazhouwy.feishubot.messaging.FeishuSender;
import com.chinazhouwy.feishubot.persistence.SqliteDatabase;
import com.chinazhouwy.feishubot.study.StudyJobService.SubmitOutcome;
import com.chinazhouwy.feishubot.study.StudyJobStore.Status;
import com.chinazhouwy.feishubot.study.StudyJobStore.StudyJob;
import com.chinazhouwy.feishubot.tool.QuantResearchTool.StudyException;
import com.chinazhouwy.feishubot.tool.QuantResearchTool.StudyReply;
import com.lark.oapi.service.im.v1.model.CreateMessageReactionReq;
import com.lark.oapi.service.im.v1.model.CreateMessageReactionResp;
import com.lark.oapi.service.im.v1.model.DeleteMessageReactionReq;
import com.lark.oapi.service.im.v1.model.DeleteMessageReactionResp;
import com.lark.oapi.service.im.v1.resource.MessageReaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** R-011 离线 SQLite 测试：覆盖消息去重、有限重试、发送失败重发、进程重建接管、过期写隔离、Typing、敏感拦截与绑定变化。 */
class StudyJobServiceTest {
    private static final String OWNER = "ou_owner_001";
    private static final String CHAT = "oc_bound_chat_001";
    private static final AppCredentials BOUND_CREDS = new AppCredentials("cli_app", "sec_app", OWNER, CHAT);
    private static final FeishuAccessGuard OWNER_GUARD = new FeishuAccessGuard(Set.of(OWNER));

    @TempDir
    Path tempDir;

    @Test
    void deduplicatesByMessageIdAndMaintainsStable32HexJobIdAndDeliveryUuid() throws Exception {
        Path dbFile = tempDir.resolve("dedup.db");
        MutableClock clock = new MutableClock(1_760_000_000_000L);
        List<SentRecord> sent = new ArrayList<>();
        List<String> runnerJobIds = new ArrayList<>();

        try (SqliteDatabase db = new SqliteDatabase(dbFile);
             StudyJobService svc = newService(db, BOUND_CREDS, OWNER_GUARD, recordingSender(sent),
                     (idea, jobId) -> {
                         runnerJobIds.add(jobId);
                         return new StudyReply("deepseek-v4.1-flash", "**自主研究** 512890 完成");
                     }, clock, "w-dedup")) {

            var first = svc.submit("om_msg_1", CHAT, OWNER, "自主研究 512890 60日均线趋势策略");
            var dup = svc.submit("om_msg_1", CHAT, OWNER, "自主研究 512890 60日均线趋势策略");

            assertThat(first.outcome()).isEqualTo(SubmitOutcome.ACCEPTED);
            assertThat(dup.outcome()).isEqualTo(SubmitOutcome.DUPLICATE);
            assertThat(first.job().jobId()).matches("[0-9a-f]{32}");
            assertThat(dup.job().jobId()).isEqualTo(first.job().jobId());
            assertThat(dup.job().deliveryUuid()).isEqualTo(first.job().deliveryUuid());
            assertThat(dup.replyText()).isNull();

            assertThat(svc.processNext()).isTrue();
            assertThat(svc.processNext()).isFalse();

            assertThat(runnerJobIds).containsExactly(first.job().jobId());
            assertThat(sent).hasSize(1);
            assertThat(sent.getFirst().chatId()).isEqualTo(CHAT);
            assertThat(sent.getFirst().uuid()).isEqualTo(first.job().deliveryUuid());
            assertThat(sent.getFirst().text())
                    .startsWith("模型 · OpenCode Go · DeepSeek V4.1 Flash\n──────────\n")
                    .contains("512890 完成");

            StudyJob done = svc.store().findByJobId(first.job().jobId()).orElseThrow();
            assertThat(done.status()).isEqualTo(Status.DONE);
            assertThat(done.runAttempts()).isEqualTo(1);
            assertThat(done.sendAttempts()).isEqualTo(1);
            assertThat(svc.formatProgress(CHAT, OWNER)).contains("已完成并已发送").contains(done.shortId());
        }
    }

    @Test
    void retriesTransientErrorsWithSameJobIdAndNeverLeaksRawErrorsOnPermanentFailure() throws Exception {
        Path dbFile = tempDir.resolve("retry.db");
        MutableClock clock = new MutableClock(1_760_000_000_000L);
        List<SentRecord> sent = new ArrayList<>();
        List<String> transientJobIds = new ArrayList<>();
        AtomicInteger transientCount = new AtomicInteger();

        try (SqliteDatabase db = new SqliteDatabase(dbFile);
             StudyJobService svc = newService(db, BOUND_CREDS, OWNER_GUARD, recordingSender(sent),
                     (idea, jobId) -> {
                         if (idea.contains("512890")) {
                             transientJobIds.add(jobId);
                             int attempt = transientCount.incrementAndGet();
                             if (attempt == 1) throw new StudyException("HTTP 429 sk-secret12345", true);
                             if (attempt == 2) throw new IOException("socket EOF");
                             return new StudyReply("minimax-m4", "512890 重试后成功");
                         }
                         if (idea.contains("510300")) {
                             throw new StudyException("不支持的指标 /etc/quantlab/llm.env", false);
                         }
                         throw new IllegalStateException("internal NPE oc_sk_topsecret999");
                     }, clock, "w-retry")) {

            // 1) 临时错误：重试固定同一 job_id，第 3 次成功
            var okSub = svc.submit("om_retry_ok", CHAT, OWNER, "自主研究 512890 临时故障恢复");
            assertThat(svc.processNext()).isTrue();
            StudyJob after1 = svc.store().findByJobId(okSub.job().jobId()).orElseThrow();
            assertThat(after1.status()).isEqualTo(Status.QUEUED);
            assertThat(after1.runAttempts()).isEqualTo(1);
            assertThat(svc.processNext()).isFalse(); // 未到退避时间

            clock.advanceSeconds(35);
            assertThat(svc.processNext()).isTrue();
            StudyJob after2 = svc.store().findByJobId(okSub.job().jobId()).orElseThrow();
            assertThat(after2.status()).isEqualTo(Status.QUEUED);
            assertThat(after2.runAttempts()).isEqualTo(2);

            clock.advanceSeconds(65);
            assertThat(svc.processNext()).isTrue();
            StudyJob after3 = svc.store().findByJobId(okSub.job().jobId()).orElseThrow();
            assertThat(after3.status()).isEqualTo(Status.DONE);
            assertThat(transientJobIds).hasSize(3).containsOnly(okSub.job().jobId());
            assertThat(sent).hasSize(1);
            assertThat(sent.getFirst().text()).contains("MiniMax M4").contains("512890 重试后成功");

            // 2) 非临时错误：不重试，不泄露异常原文
            var permSub = svc.submit("om_perm_err", CHAT, OWNER, "自主研究 510300 不可重试错误");
            assertThat(svc.processNext()).isTrue();
            assertThat(svc.processNext()).isFalse();
            StudyJob permJob = svc.store().findByJobId(permSub.job().jobId()).orElseThrow();
            assertThat(permJob.status()).isEqualTo(Status.FAILED);
            assertThat(permJob.runAttempts()).isEqualTo(1);
            assertThat(sent).hasSize(2);
            assertThat(sent.get(1).text())
                    .contains("研究未完成，未换用其他策略")
                    .doesNotContain("llm.env")
                    .doesNotContain("不支持的指标");

            // 3) 意外 RuntimeException：不重试，不泄露异常原文或密钥
            var rtSub = svc.submit("om_rt_err", CHAT, OWNER, "自主研究 518880 内部异常");
            assertThat(svc.processNext()).isTrue();
            assertThat(svc.processNext()).isFalse();
            StudyJob rtJob = svc.store().findByJobId(rtSub.job().jobId()).orElseThrow();
            assertThat(rtJob.status()).isEqualTo(Status.FAILED);
            assertThat(rtJob.runAttempts()).isEqualTo(1);
            assertThat(sent).hasSize(3);
            assertThat(sent.get(2).text())
                    .contains("内部异常")
                    .doesNotContain("NPE")
                    .doesNotContain("oc_sk_topsecret999");

            // 4) 临时错误耗尽最大重试次数：有限重试 3 次后转 FAILED 并发送安全提示
            var exhaustRunner = new AtomicInteger();
            try (StudyJobService exhaustSvc = newService(db, BOUND_CREDS, OWNER_GUARD, recordingSender(sent),
                    (idea, jobId) -> {
                        exhaustRunner.incrementAndGet();
                        throw new StudyException("transient upstream secret-token=Bearer abcdef12345", true);
                    }, clock, "w-retry-exhaust")) {
                var exSub = exhaustSvc.submit("om_retry_exhaust", CHAT, OWNER, "自主研究 513100 临时重试耗尽");
                assertThat(exhaustSvc.processNext()).isTrue();
                clock.advanceSeconds(35);
                assertThat(exhaustSvc.processNext()).isTrue();
                clock.advanceSeconds(65);
                assertThat(exhaustSvc.processNext()).isTrue();
                clock.advanceSeconds(120);
                assertThat(exhaustSvc.processNext()).isFalse();

                StudyJob exJob = exhaustSvc.store().findByJobId(exSub.job().jobId()).orElseThrow();
                assertThat(exJob.status()).isEqualTo(Status.FAILED);
                assertThat(exJob.runAttempts()).isEqualTo(3);
                assertThat(exhaustRunner.get()).isEqualTo(3);
                assertThat(sent).hasSize(4);
                assertThat(sent.get(3).text())
                        .contains("最大重试次数")
                        .doesNotContain("abcdef12345")
                        .doesNotContain("upstream");
            }
        }
    }

    @Test
    void savesResultBeforeSendingAndRetriesOnlyDeliveryWithStableUuid() throws Exception {
        Path dbFile = tempDir.resolve("send-retry.db");
        MutableClock clock = new MutableClock(1_760_000_000_000L);
        AtomicInteger studyRuns = new AtomicInteger();
        AtomicInteger sendAttempts = new AtomicInteger();
        List<SentRecord> attemptedSends = new ArrayList<>();

        FeishuSender flakySender = FeishuSender.withIdempotentDelivery((chatId, text, uuid) -> {
            attemptedSends.add(new SentRecord(chatId, text, uuid));
            if (sendAttempts.incrementAndGet() <= 2) {
                throw new IOException("feishu temporary 503");
            }
        });

        try (SqliteDatabase db = new SqliteDatabase(dbFile);
             StudyJobService svc = newService(db, BOUND_CREDS, OWNER_GUARD, flakySender,
                     (idea, jobId) -> {
                         studyRuns.incrementAndGet();
                         return new StudyReply("deepseek-v4.1-flash", "已保存的完整回测结论");
                     }, clock, "w-send")) {

            var sub = svc.submit("om_send_flaky", CHAT, OWNER, "自主研究 512890 发送失败重试");
            String expectedUuid = sub.job().deliveryUuid();

            // 第 1 次执行研究并首次发送失败：结果必须已持久化，状态转为 READY_TO_SEND
            assertThat(svc.processNext()).isTrue();
            StudyJob afterSendFail1 = svc.store().findByJobId(sub.job().jobId()).orElseThrow();
            assertThat(afterSendFail1.status()).isEqualTo(Status.READY_TO_SEND);
            assertThat(afterSendFail1.resultText()).contains("模型 · OpenCode Go · DeepSeek V4.1 Flash").contains("已保存的完整回测结论");
            assertThat(afterSendFail1.sendAttempts()).isEqualTo(1);
            assertThat(studyRuns.get()).isEqualTo(1);
            assertThat(svc.formatProgress(CHAT, OWNER)).contains("待重发结果");

            // 第 2 次仅重发仍失败
            clock.advanceSeconds(35);
            assertThat(svc.processNext()).isTrue();
            StudyJob afterSendFail2 = svc.store().findByJobId(sub.job().jobId()).orElseThrow();
            assertThat(afterSendFail2.status()).isEqualTo(Status.READY_TO_SEND);
            assertThat(afterSendFail2.sendAttempts()).isEqualTo(2);
            assertThat(studyRuns.get()).isEqualTo(1);

            // 第 3 次重发成功，全程使用同一稳定飞书 UUID，绝不重跑研究
            clock.advanceSeconds(65);
            assertThat(svc.processNext()).isTrue();
            StudyJob done = svc.store().findByJobId(sub.job().jobId()).orElseThrow();
            assertThat(done.status()).isEqualTo(Status.DONE);
            assertThat(done.sendAttempts()).isEqualTo(3);
            assertThat(studyRuns.get()).isEqualTo(1);
            assertThat(attemptedSends).hasSize(3);
            assertThat(attemptedSends).extracting(SentRecord::uuid).containsOnly(expectedUuid);
        }
    }

    @Test
    void marksSendFailedWhenDeliveryRetriesExhaustWithoutRerunningStudy() throws Exception {
        Path dbFile = tempDir.resolve("send-exhaust.db");
        MutableClock clock = new MutableClock(1_760_000_000_000L);
        AtomicInteger studyRuns = new AtomicInteger();
        AtomicInteger sendCalls = new AtomicInteger();

        FeishuSender alwaysFailSender = FeishuSender.withIdempotentDelivery((chatId, text, uuid) -> {
            sendCalls.incrementAndGet();
            throw new IOException("feishu down");
        });

        try (SqliteDatabase db = new SqliteDatabase(dbFile);
             StudyJobService svc = new StudyJobService(
                     db, BOUND_CREDS, OWNER_GUARD, alwaysFailSender, null,
                     (idea, jobId) -> {
                         studyRuns.incrementAndGet();
                         return new StudyReply("deepseek-v4.1-flash", "研究成功但飞书不可达");
                     }, clock, "w-exhaust", false, false,
                     3, 2, Duration.ofMinutes(2), Duration.ofSeconds(45),
                     Duration.ofSeconds(30), Duration.ofSeconds(30))) {

            var sub = svc.submit("om_send_exhaust", CHAT, OWNER, "自主研究 512890 发送耗尽");
            assertThat(svc.processNext()).isTrue();
            clock.advanceSeconds(35);
            assertThat(svc.processNext()).isTrue();
            clock.advanceSeconds(120);
            assertThat(svc.processNext()).isFalse();

            StudyJob job = svc.store().findByJobId(sub.job().jobId()).orElseThrow();
            assertThat(job.status()).isEqualTo(Status.SEND_FAILED);
            assertThat(job.isSucceededResult()).isTrue();
            assertThat(studyRuns.get()).isEqualTo(1);
            assertThat(sendCalls.get()).isEqualTo(2);
            assertThat(svc.formatProgress(CHAT, OWNER)).contains("结果发送失败");
        }
    }

    @Test
    void recoversAcrossProcessRebuildForQueuedRunningAndSendingJobs() throws Exception {
        Path dbFile = tempDir.resolve("restart.db");
        MutableClock clock = new MutableClock(1_760_000_000_000L);

        // --- 进程 1：制造 3 类崩溃现场（QUEUED、RUNNING 租约未释放、SENDING 已存结果未标 DONE） ---
        String queuedJobId;
        String runningJobId;
        String sendingJobId;
        String sendingUuid;

        try (SqliteDatabase db1 = new SqliteDatabase(dbFile);
             StudyJobService proc1 = newService(db1, BOUND_CREDS, OWNER_GUARD, recordingSender(new ArrayList<>()),
                     (idea, jobId) -> new StudyReply("deepseek-v4.1-flash", "unused"), clock, "proc-1")) {

            StudyJobStore store1 = proc1.store();

            // 1) 提交 om_r 并领取为 RUNNING 租约（租约至 T0 + 120s），模拟执行中进程被 kill
            runningJobId = proc1.submit("om_r", CHAT, OWNER, "自主研究 510300 执行中崩溃").job().jobId();
            StudyJob rClaimed = store1.claimNext("proc-1", CHAT, OWNER, clock.millis(), 120_000, 45_000, "exhausted").orElseThrow();
            assertThat(rClaimed.jobId()).isEqualTo(runningJobId);
            assertThat(rClaimed.status()).isEqualTo(Status.RUNNING);

            // 2) 提交 om_s、领取并保存结果进入 SENDING（租约至 T0 + 46s），模拟发送前进程被 kill
            clock.advanceSeconds(1);
            sendingJobId = proc1.submit("om_s", CHAT, OWNER, "自主研究 518880 发送中崩溃").job().jobId();
            StudyJob sClaimed = store1.claimNext("proc-1", CHAT, OWNER, clock.millis(), 120_000, 45_000, "exhausted").orElseThrow();
            assertThat(sClaimed.jobId()).isEqualTo(sendingJobId);
            StudyJob sSending = store1.saveResultForDelivery(
                    sClaimed.jobId(), sClaimed.leaseEpoch(), "deepseek-v4.1-flash",
                    "模型 · OpenCode Go · DeepSeek V4.1 Flash\n──────────\n重启前已保存结果",
                    clock.millis() + 45_000, clock.millis()).orElseThrow();
            sendingUuid = sSending.deliveryUuid();

            // 3) 提交 om_q 保持 QUEUED（模拟刚登记尚未开始执行即重启）
            clock.advanceSeconds(1);
            queuedJobId = proc1.submit("om_q", CHAT, OWNER, "自主研究 512890 排队中重启").job().jobId();
        }

        // --- 进程 2：使用同一 SQLite 文件重建数据库连接与任务服务 ---
        List<SentRecord> proc2Sent = new ArrayList<>();
        List<String> proc2RunJobIds = new ArrayList<>();

        try (SqliteDatabase db2 = new SqliteDatabase(dbFile);
             StudyJobService proc2 = newService(db2, BOUND_CREDS, OWNER_GUARD, recordingSender(proc2Sent),
                     (idea, jobId) -> {
                         proc2RunJobIds.add(jobId);
                         return new StudyReply("deepseek-v4.1-flash", "进程2接管完成:" + jobId);
                     }, clock, "proc-2")) {

            // 此时 om_r 与 om_s 租约尚未过期，只应处理已就绪的 om_q
            assertThat(proc2.processNext()).isTrue();
            assertThat(proc2.processNext()).isFalse();
            assertThat(proc2RunJobIds).containsExactly(queuedJobId);

            // 推进 50 秒：om_s 的 45 秒发送租约过期，om_r 的 120 秒运行租约未过期 -> 只重发 om_s，绝不重跑研究
            clock.advanceSeconds(50);
            assertThat(proc2.processNext()).isTrue();
            assertThat(proc2.processNext()).isFalse();
            assertThat(proc2RunJobIds).containsExactly(queuedJobId); // 未重跑 sendingJobId!
            assertThat(proc2.store().findByJobId(sendingJobId).orElseThrow().status()).isEqualTo(Status.DONE);
            assertThat(proc2Sent.get(1).uuid()).isEqualTo(sendingUuid);
            assertThat(proc2Sent.get(1).text()).contains("重启前已保存结果");

            // 再推进 80 秒：om_r 的 120 秒运行租约过期 -> 进程 2 自动接管并以同一 job_id 执行并发送
            clock.advanceSeconds(80);
            assertThat(proc2.processNext()).isTrue();
            assertThat(proc2.processNext()).isFalse();
            assertThat(proc2RunJobIds).containsExactly(queuedJobId, runningJobId);

            StudyJob recoveredRun = proc2.store().findByJobId(runningJobId).orElseThrow();
            assertThat(recoveredRun.status()).isEqualTo(Status.DONE);
            assertThat(recoveredRun.leaseEpoch()).isGreaterThanOrEqualTo(2L);
            assertThat(recoveredRun.runAttempts()).isEqualTo(2);
            assertThat(proc2Sent).hasSize(3);
        }
    }

    @Test
    void enforcesSingleLeaseAndIsolatesStaleWorkerWriteAfterTakeover() throws Exception {
        Path dbFile = tempDir.resolve("fencing.db");
        MutableClock clock = new MutableClock(1_760_000_000_000L);
        List<SentRecord> sent = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch worker1Started = new CountDownLatch(1);
        CountDownLatch releaseWorker1 = new CountDownLatch(1);
        List<String> runnerJobIds = Collections.synchronizedList(new ArrayList<>());

        try (SqliteDatabase db = new SqliteDatabase(dbFile);
             StudyJobService worker1 = newService(db, BOUND_CREDS, OWNER_GUARD, recordingSender(sent),
                     (idea, jobId) -> {
                         runnerJobIds.add("w1:" + jobId);
                         worker1Started.countDown();
                         releaseWorker1.await(5, TimeUnit.SECONDS);
                         return new StudyReply("deepseek-v4.1-flash", "来自过期旧任期Worker1的结果");
                     }, clock, "worker-1");
             StudyJobService worker2 = newService(db, BOUND_CREDS, OWNER_GUARD, recordingSender(sent),
                     (idea, jobId) -> {
                         runnerJobIds.add("w2:" + jobId);
                         return new StudyReply("kimi-k3.1-pro", "来自接管新任期Worker2的结果");
                     }, clock, "worker-2");
             ExecutorService pool = Executors.newSingleThreadExecutor()) {

            var sub = worker1.submit("om_fence", CHAT, OWNER, "自主研究 512890 过期写隔离");
            Future<Boolean> w1Future = pool.submit(worker1::processNext);
            assertThat(worker1Started.await(3, TimeUnit.SECONDS)).isTrue();

            // 租约未过期时，Worker2 不可重复领取同一任务
            assertThat(worker2.processNext()).isFalse();

            // 租约过期后，Worker2 接管并以同一 job_id 完成研究并发送
            clock.advanceSeconds(125);
            assertThat(worker2.processNext()).isTrue();
            assertThat(sent).hasSize(1);
            assertThat(sent.getFirst().text()).contains("Kimi K3.1 Pro").contains("Worker2的结果");

            // 放行卡顿的旧任期 Worker1：其写回必须被 lease_epoch 拦截且不得发送任何消息
            releaseWorker1.countDown();
            assertThat(w1Future.get(3, TimeUnit.SECONDS)).isTrue();

            assertThat(sent).hasSize(1);
            assertThat(runnerJobIds).containsExactly("w1:" + sub.job().jobId(), "w2:" + sub.job().jobId());
            StudyJob finalJob = worker2.store().findByJobId(sub.job().jobId()).orElseThrow();
            assertThat(finalJob.status()).isEqualTo(Status.DONE);
            assertThat(finalJob.resultText()).contains("Worker2的结果").doesNotContain("Worker1");
        }
    }

    @Test
    void togglesTypingReactionAroundStudyRunAndRenewsLeaseWhileRunning() throws Exception {
        Path dbFile = tempDir.resolve("typing-lease.db");
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        List<SentRecord> sent = new ArrayList<>();

        MessageReaction reactions = mock(MessageReaction.class);
        CreateMessageReactionResp createResp = mock(CreateMessageReactionResp.class, RETURNS_DEEP_STUBS);
        when(createResp.success()).thenReturn(true);
        when(createResp.getData().getReactionId()).thenReturn("rx-typing-1");
        DeleteMessageReactionResp deleteResp = mock(DeleteMessageReactionResp.class);
        when(deleteResp.success()).thenReturn(true);

        when(reactions.create(any(CreateMessageReactionReq.class))).thenAnswer(inv -> {
            CreateMessageReactionReq req = inv.getArgument(0);
            events.add("typing:on:" + req.getMessageId());
            return createResp;
        });
        when(reactions.delete(any(DeleteMessageReactionReq.class))).thenAnswer(inv -> {
            DeleteMessageReactionReq req = inv.getArgument(0);
            events.add("typing:off:" + req.getMessageId());
            return deleteResp;
        });

        FeishuSender senderWithTyping = FeishuSender.withIdempotentDelivery(
                (chatId, text, uuid) -> sent.add(new SentRecord(chatId, text, uuid)), reactions);

        AtomicLong initialLease = new AtomicLong();
        AtomicLong renewedLease = new AtomicLong();

        try (SqliteDatabase db = new SqliteDatabase(dbFile);
             StudyJobService svc = new StudyJobService(
                     db, BOUND_CREDS, OWNER_GUARD, senderWithTyping, null,
                     (idea, jobId) -> {
                         events.add("study:run");
                         StudyJobStore s = new StudyJobStore(db);
                         long baseLease = s.findByJobId(jobId).orElseThrow().leaseUntilMs();
                         initialLease.set(baseLease);
                         long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                         long currentLease = baseLease;
                         while (currentLease <= baseLease && System.nanoTime() < deadline) {
                             Thread.sleep(25);
                             currentLease = s.findByJobId(jobId).orElseThrow().leaseUntilMs();
                         }
                         renewedLease.set(currentLease);
                         return new StudyReply("deepseek-v4.1-flash", "带Typing与续租的研究完成");
                     },
                     Clock.systemUTC(), "w-typing", false, false,
                     3, 3, Duration.ofMillis(180), Duration.ofSeconds(10),
                     Duration.ofSeconds(1), Duration.ofSeconds(1))) {

            svc.submit("om_typing_1", CHAT, OWNER, "自主研究 512890 验证Typing与续租");
            assertThat(svc.processNext()).isTrue();

            assertThat(events).containsExactly("typing:on:om_typing_1", "study:run", "typing:off:om_typing_1");
            assertThat(renewedLease.get()).isGreaterThan(initialLease.get());
            assertThat(sent).hasSize(1);
        }
    }

    @Test
    void blocksSensitiveAccountInputsAndRefusesDeliveryWhenChatBindingChanges() throws Exception {
        Path dbFile = tempDir.resolve("security-binding.db");
        MutableClock clock = new MutableClock(1_760_000_000_000L);
        List<SentRecord> sent = new ArrayList<>();
        AtomicInteger studyCalls = new AtomicInteger();

        String queuedJobId;
        String readyJobId;

        try (SqliteDatabase db = new SqliteDatabase(dbFile);
             StudyJobService svcOld = newService(db, BOUND_CREDS, OWNER_GUARD, recordingSender(sent),
                     (idea, jobId) -> {
                         studyCalls.incrementAndGet();
                         return new StudyReply("deepseek-v4.1-flash", "原绑定会话的研究结果");
                     }, clock, "w-old")) {

            // 1) 敏感账户/持仓/号码/凭据必须拦截，绝不落库也不调用研究
            List<String> sensitiveInputs = List.of(
                    "自主研究 用我的支付宝持仓12万回测 512890",
                    "自定义回测 512890 按天天基金持仓明细模拟",
                    "自主研究 512890 手机号 13812345678",
                    "自主研究 512890 api_key=sk-secret999888"
            );
            for (int i = 0; i < sensitiveInputs.size(); i++) {
                var rejected = svcOld.submit("om_sens_" + i, CHAT, OWNER, sensitiveInputs.get(i));
                assertThat(rejected.outcome()).isEqualTo(SubmitOutcome.REJECTED);
                assertThat(rejected.job()).isNull();
                assertThat(rejected.replyText())
                        .contains("敏感信息")
                        .doesNotContain("支付宝", "天天基金", "13812345678", "sk-secret999888");
            }
            assertThat(svcOld.store().listRecent(CHAT, OWNER, 10)).isEmpty();
            assertThat(studyCalls.get()).isZero();

            // 非本人/非绑定会话不可提交也不可查进度
            assertThat(svcOld.submit("om_bad_user", CHAT, "ou_stranger", "自主研究 512890").outcome())
                    .isEqualTo(SubmitOutcome.UNAUTHORIZED);
            assertThat(svcOld.submit("om_bad_chat", "oc_other", OWNER, "自主研究 512890").outcome())
                    .isEqualTo(SubmitOutcome.UNAUTHORIZED);
            assertThat(svcOld.formatProgress(CHAT, "ou_stranger")).isNull();
            assertThat(svcOld.formatProgress("oc_other", OWNER)).isNull();

            // 2) 在旧绑定下准备两条任务：一条已算完待重发 READY_TO_SEND，一条 QUEUED
            StudyJobStore store = svcOld.store();
            readyJobId = svcOld.submit("om_bind_ready", CHAT, OWNER, "自主研究 510300 旧绑定待发").job().jobId();
            StudyJob claimedReady = store.claimNext("w-old", CHAT, OWNER, clock.millis(), 120_000, 45_000, "ex").orElseThrow();
            assertThat(claimedReady.jobId()).isEqualTo(readyJobId);
            StudyJob sending = store.saveResultForDelivery(claimedReady.jobId(), claimedReady.leaseEpoch(),
                    "deepseek-v4.1-flash", "模型 · OpenCode Go · DeepSeek V4.1 Flash\n──────────\n旧会话结果",
                    clock.millis() + 45_000, clock.millis()).orElseThrow();
            store.recordDeliveryFailure(sending.jobId(), sending.leaseEpoch(), sending.sendAttempts(),
                    sending.maxSendAttempts(), clock.millis(), clock.millis());

            clock.advanceSeconds(1);
            queuedJobId = svcOld.submit("om_bind_q", CHAT, OWNER, "自主研究 512890 旧绑定排队").job().jobId();
            clock.advanceSeconds(5);
        }

        // 3) 重启后绑定会话变更为 oc_new_chat：严禁执行或错发到旧会话或新会话，也不可跨会话查进度
        AppCredentials changedChatCreds = new AppCredentials("cli_app", "sec_app", OWNER, "oc_new_chat");
        try (SqliteDatabase db = new SqliteDatabase(dbFile);
             StudyJobService svcChangedChat = newService(db, changedChatCreds, OWNER_GUARD, recordingSender(sent),
                     (idea, jobId) -> {
                         studyCalls.incrementAndGet();
                         return new StudyReply("deepseek-v4.1-flash", "不应被执行");
                     }, clock, "w-new-chat")) {

            assertThat(svcChangedChat.processNext()).isFalse();
            assertThat(studyCalls.get()).isZero();
            assertThat(sent).isEmpty();
            assertThat(svcChangedChat.formatProgress("oc_new_chat", OWNER)).isEqualTo("最近没有研究任务。");
            assertThat(svcChangedChat.formatProgress(CHAT, OWNER)).isNull();
            assertThat(svcChangedChat.store().findByJobId(readyJobId).orElseThrow().status())
                    .isEqualTo(Status.READY_TO_SEND);
            assertThat(svcChangedChat.store().findByJobId(queuedJobId).orElseThrow().status())
                    .isEqualTo(Status.QUEUED);
        }

        // 4) 重启后解除绑定（boundChatId = null）：同样严禁执行或错发
        AppCredentials unboundCreds = new AppCredentials("cli_app", "sec_app");
        try (SqliteDatabase db = new SqliteDatabase(dbFile);
             StudyJobService svcUnbound = newService(db, unboundCreds, new FeishuAccessGuard(Set.of()),
                     recordingSender(sent),
                     (idea, jobId) -> {
                         studyCalls.incrementAndGet();
                         return new StudyReply("deepseek-v4.1-flash", "不应被执行");
                     }, clock, "w-unbound")) {

            assertThat(svcUnbound.processNext()).isFalse();
            assertThat(studyCalls.get()).isZero();
            assertThat(sent).isEmpty();
        }
    }

    private static StudyJobService newService(SqliteDatabase db, AppCredentials creds, FeishuAccessGuard guard,
                                              FeishuSender sender, StudyJobService.StudyRunner runner,
                                              Clock clock, String workerId) {
        return new StudyJobService(
                db, creds, guard, sender, null, runner, clock, workerId,
                false, false,
                3, 5,
                Duration.ofMinutes(2), Duration.ofSeconds(45),
                Duration.ofSeconds(30), Duration.ofSeconds(30));
    }

    private static FeishuSender recordingSender(List<SentRecord> sent) {
        return FeishuSender.withIdempotentDelivery((chatId, text, uuid) -> sent.add(new SentRecord(chatId, text, uuid)));
    }

    private record SentRecord(String chatId, String text, String uuid) {}

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        private MutableClock(long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        void advanceSeconds(long seconds) {
            millis.addAndGet(seconds * 1_000L);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    }
}
