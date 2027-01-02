package com.chinazhouwy.feishubot.study;

import com.chinazhouwy.feishubot.bot.ReplyModelMiddleware;
import com.chinazhouwy.feishubot.messaging.AppCredentials;
import com.chinazhouwy.feishubot.messaging.FeishuAccessGuard;
import com.chinazhouwy.feishubot.messaging.FeishuSender;
import com.chinazhouwy.feishubot.monitor.AgentEventStore;
import com.chinazhouwy.feishubot.monitor.LogSanitizer;
import com.chinazhouwy.feishubot.persistence.SqliteDatabase;
import com.chinazhouwy.feishubot.reminder.ChinaTradingCalendar;
import com.chinazhouwy.feishubot.study.StudyJobStore.Status;
import com.chinazhouwy.feishubot.study.StudyJobStore.StudyJob;
import com.chinazhouwy.feishubot.tool.QuantResearchTool;
import io.agentscope.core.agent.RuntimeContext;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * R-011 飞书公开策略研究异步任务中心：仅承接已绑定本人私聊的直接研究请求与“研究进度”查询。
 *
 * <p>核心机制：
 * <ul>
 *   <li>提交即落库（{@code message_id} 唯一），并立即异步触发执行，同时由 Spring 每分钟轮询兜底接管。</li>
 *   <li>单任务独立租约与单调递增 {@code lease_epoch}，运行期间自动续租、重启后自动接管、过期写回严格隔离。</li>
 *   <li>调用 {@link QuantResearchTool#runStudy(String, String)} 固定传入同一 32 位小写 hex {@code job_id}，仅对临时错误有限重试。</li>
 *   <li>先持久化格式化结果（含模型标识）再通过稳定飞书 UUID 投递；发送失败只重发不重跑研究。</li>
 *   <li>保留敏感/个人账户输入拦截，每次执行与发送前均核验当前绑定私聊与本人身份，绝不外泄异常原文。</li>
 * </ul>
 */
@Component
public final class StudyJobService implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(StudyJobService.class);

    static final int DEFAULT_MAX_RUN_ATTEMPTS = 3;
    static final int DEFAULT_MAX_SEND_ATTEMPTS = 5;
    static final int MAX_IDEA_CHARS = 3_000;
    private static final int PROGRESS_LIMIT = 5;

    static final Duration DEFAULT_RUN_LEASE = Duration.ofMinutes(2);
    static final Duration DEFAULT_SEND_LEASE = Duration.ofSeconds(45);
    static final Duration DEFAULT_RUN_RETRY_DELAY = Duration.ofSeconds(30);
    static final Duration DEFAULT_SEND_RETRY_DELAY = Duration.ofSeconds(30);

    static final String SENSITIVE_REJECT_NOTICE =
            "检测到疑似个人账户、持仓或敏感信息，已拒绝作为公开策略研究提交。个人持仓请使用账本命令，公开研究请仅描述公开标的与规则。";
    static final String INVALID_INPUT_NOTICE =
            "研究内容为空或超过 3000 字，请精简公开策略假设后重试。";
    static final String NON_RETRYABLE_NOTICE =
            "研究未完成，未换用其他策略。本次公开策略请求未被研究服务受理，请检查标的与规则描述后重新发起。";
    static final String RETRY_EXHAUSTED_NOTICE =
            "研究未完成，未换用其他策略。研究服务暂时不可用，已达最大重试次数，请稍后重新发起。";
    static final String LEASE_EXHAUSTED_NOTICE =
            "研究未完成，未换用其他策略。任务中断后已达最大重试次数，已停止自动重试，请确认后重新发起。";
    static final String INTERNAL_ERROR_NOTICE =
            "研究未完成，未换用其他策略。执行过程中发生内部异常，已停止处理，请稍后再试。";

    private static final DateTimeFormatter SHORT_TS =
            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ChinaTradingCalendar.SHANGHAI);

    private static final Pattern SECRET_INPUT = Pattern.compile(
            "(?i)(?:bearer\\s+|oc_sk_|sk-|cli_|api[_-]?key\\s*[=:]\\s*|secret\\s*[=:]\\s*|token\\s*[=:]\\s*|password\\s*[=:]\\s*)[A-Za-z0-9._\\-]{4,}");
    private static final Pattern LONG_SENSITIVE_NUMBER = Pattern.compile("(?<!\\d)(?:\\d{11,}|\\d{17}[\\dXx])(?!\\d)");
    private static final Pattern PRIVATE_PLATFORM = Pattern.compile("支付宝|天天基金|理财通|券商二|基金[Ee]账户");
    private static final Pattern PRIVATE_ACCOUNT_PHRASE = Pattern.compile(
            "个人账本|持仓快照|持仓明细|每日明细|每日操作|最新持仓|我的持仓|基金持仓|实盘账户|真实账户|个人账户|我的账户|"
            + "资金账号|股东账号|银行卡|银行账号|账户余额|账户明细|实盘持仓|实际持仓|真实持仓|实盘成交|成交记录|记成交|查持仓|"
            + "最新估值|每日估值|对账单|交易密码|登录密码|身份证号|手机号");
    private static final Pattern PERSONAL_ASSET_PHRASE = Pattern.compile(
            "(?:我的|本人|个人|我手头|我名下|我买的|我持有|我账户|实盘).{0,8}(?:持仓|账户|账号|账本|仓位|余额|盈亏|成本|份额|资产|对账单|成交|东方财富|券商)");

    private final SqliteDatabase db;
    private final StudyJobStore store;
    private final AppCredentials credentials;
    private final FeishuAccessGuard accessGuard;
    private final FeishuSender sender;
    private final AgentEventStore eventStore;
    private final StudyRunner studyRunner;
    private final Clock clock;
    private final String workerId;
    private final boolean schedulingEnabled;
    private final boolean autoDispatch;
    private final int maxRunAttempts;
    private final int maxSendAttempts;
    private final Duration runLeaseDuration;
    private final Duration sendLeaseDuration;
    private final Duration runRetryDelay;
    private final Duration sendRetryDelay;

    private final ExecutorService workerExecutor;
    private final ScheduledExecutorService heartbeatScheduler;
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private final AtomicBoolean recheck = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    @Autowired
    public StudyJobService(SqliteDatabase db,
                           AppCredentials credentials,
                           FeishuAccessGuard accessGuard,
                           FeishuSender sender,
                           AgentEventStore eventStore,
                           @Value("${feishu.ws.enabled:true}") boolean wsEnabled,
                           @Value("${feishu.study.enabled:true}") boolean studyEnabled) {
        this(db, credentials, accessGuard, sender, eventStore,
                QuantResearchTool::runStudy,
                Clock.systemUTC(),
                "study-" + UUID.randomUUID().toString().substring(0, 8),
                wsEnabled && studyEnabled,
                wsEnabled && studyEnabled,
                DEFAULT_MAX_RUN_ATTEMPTS,
                DEFAULT_MAX_SEND_ATTEMPTS,
                DEFAULT_RUN_LEASE,
                DEFAULT_SEND_LEASE,
                DEFAULT_RUN_RETRY_DELAY,
                DEFAULT_SEND_RETRY_DELAY);
    }

    /** 离线测试构造函数：可注入可控执行器、时钟、租约时长与是否自动异步派发，避免真实网络或等待。 */
    public StudyJobService(SqliteDatabase db,
                           AppCredentials credentials,
                           FeishuAccessGuard accessGuard,
                           FeishuSender sender,
                           AgentEventStore eventStore,
                           StudyRunner studyRunner,
                           Clock clock,
                           String workerId,
                           boolean schedulingEnabled,
                           boolean autoDispatch,
                           int maxRunAttempts,
                           int maxSendAttempts,
                           Duration runLeaseDuration,
                           Duration sendLeaseDuration,
                           Duration runRetryDelay,
                           Duration sendRetryDelay) {
        this.db = Objects.requireNonNull(db, "db 不能为空");
        this.store = new StudyJobStore(db);
        this.credentials = Objects.requireNonNull(credentials, "credentials 不能为空");
        this.accessGuard = Objects.requireNonNull(accessGuard, "accessGuard 不能为空");
        this.sender = Objects.requireNonNull(sender, "sender 不能为空");
        this.eventStore = eventStore;
        this.studyRunner = Objects.requireNonNull(studyRunner, "studyRunner 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.workerId = (workerId == null || workerId.isBlank())
                ? "study-" + UUID.randomUUID().toString().substring(0, 8) : workerId;
        this.schedulingEnabled = schedulingEnabled;
        this.autoDispatch = autoDispatch;
        this.maxRunAttempts = Math.max(1, maxRunAttempts);
        this.maxSendAttempts = Math.max(1, maxSendAttempts);
        this.runLeaseDuration = Objects.requireNonNull(runLeaseDuration, "runLeaseDuration 不能为空");
        this.sendLeaseDuration = Objects.requireNonNull(sendLeaseDuration, "sendLeaseDuration 不能为空");
        this.runRetryDelay = Objects.requireNonNull(runRetryDelay, "runRetryDelay 不能为空");
        this.sendRetryDelay = Objects.requireNonNull(sendRetryDelay, "sendRetryDelay 不能为空");
        this.workerExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("feishu-study-worker-", 0).factory());
        this.heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r ->
                Thread.ofPlatform().daemon(true).name("feishu-study-lease").unstarted(r));
    }

    public StudyJobStore store() {
        return store;
    }

    /** 本人查询研究进度的确定性指令匹配。 */
    public static boolean isStatusQuery(String text) {
        if (text == null) return false;
        String normalized = text.strip().replaceAll("[？?。！!\\s]+$", "");
        return normalized.equals("研究进度")
                || normalized.equals("查看研究进度")
                || normalized.equals("查研究进度")
                || normalized.equals("研究任务进度")
                || normalized.equals("研究状态");
    }

    /** 拦截疑似包含个人账户、持仓、凭据或长号码的请求，禁止作为公开策略研究提交。 */
    public static boolean containsSensitiveAccountInput(String text) {
        if (text == null || text.isBlank()) return false;
        String stripped = text.strip();
        return SECRET_INPUT.matcher(stripped).find()
                || LONG_SENSITIVE_NUMBER.matcher(stripped).find()
                || PRIVATE_PLATFORM.matcher(stripped).find()
                || PRIVATE_ACCOUNT_PHRASE.matcher(stripped).find()
                || PERSONAL_ASSET_PHRASE.matcher(stripped).find();
    }

    /** 校验权限与输入安全后登记异步研究任务，并尽快触发后台执行。 */
    public SubmitResult submit(String messageId, String chatId, String ownerOpenId, String text) {
        return submitInternal(messageId, chatId, ownerOpenId, text, autoDispatch);
    }

    /**
     * 供飞书入口调用：先持久化任务再发送受理/拒绝提示，最后触发后台立即执行，
     * 避免极快返回时结果先于受理回执发出，且受理回执发送失败绝不影响已落库任务的执行。
     */
    public SubmitResult handleInboundStudy(String messageId, String chatId, String ownerOpenId, String text) {
        SubmitResult result = submitInternal(messageId, chatId, ownerOpenId, text, false);
        if (result.replyText() != null) {
            try {
                sender.sendText(chatId, result.replyText(), result.replyUuid());
            } catch (Exception e) {
                log.warn("发送研究受理或提示消息失败 messageId={} outcome={} err={}",
                        messageId, result.outcome(), e.getClass().getSimpleName());
            }
        }
        if (result.outcome() == SubmitOutcome.ACCEPTED && autoDispatch) {
            triggerDrainAsync();
        }
        return result;
    }

    private SubmitResult submitInternal(String messageId, String chatId, String ownerOpenId,
                                        String text, boolean dispatchNow) {
        if (!matchesCurrentBinding(chatId, ownerOpenId)) {
            log.warn("拒绝非绑定本人私聊提交研究任务 openId={} chatId={}",
                    LogSanitizer.maskId(ownerOpenId), LogSanitizer.maskId(chatId));
            return SubmitResult.unauthorized();
        }
        if (messageId == null || messageId.isBlank()) {
            return SubmitResult.rejected("消息编号缺失，无法登记研究任务。", null);
        }
        if (text == null || text.isBlank() || text.strip().length() > MAX_IDEA_CHARS) {
            return SubmitResult.rejected(INVALID_INPUT_NOTICE, stableRejectUuid(messageId));
        }
        String idea = text.strip();
        if (containsSensitiveAccountInput(idea)) {
            log.warn("拒绝含敏感或账户信息的研究请求 messageId={} chatId={}",
                    messageId, LogSanitizer.maskId(chatId));
            emitRawEvent(chatId, messageId, "STUDY_JOB", "REJECTED", "quant_study", "sensitive_input");
            return SubmitResult.rejected(SENSITIVE_REJECT_NOTICE, stableRejectUuid(messageId));
        }

        String jobId = stableJobId(chatId, messageId);
        String deliveryUuid = stableDeliveryUuid(jobId);
        long now = clock.millis();
        var inserted = store.insertIfAbsent(
                jobId, messageId, chatId, ownerOpenId, idea,
                maxRunAttempts, maxSendAttempts, deliveryUuid, now);
        StudyJob job = inserted.job();
        if (!inserted.created()) {
            log.info("忽略重复研究任务提交 messageId={} jobId={}", messageId, job.jobId());
            return SubmitResult.duplicate(job);
        }
        emitEvent(job, "STUDY_JOB", "QUEUED", job.jobId(), "已登记异步研究任务");
        log.info("已登记异步研究任务 jobId={} messageId={} chatId={}",
                job.jobId(), messageId, LogSanitizer.maskId(chatId));
        if (dispatchNow) {
            triggerDrainAsync();
        }
        String ack = "已登记研究任务（编号 " + job.shortId() + "），后台执行中，完成后会自动发送结果。可发「研究进度」查看状态。";
        return SubmitResult.accepted(job, ack, stableAckUuid(job.jobId()));
    }

    /** 返回当前绑定本人私聊最近的研究任务状态；权限不符时返回 null。 */
    public String formatProgress(String chatId, String ownerOpenId) {
        if (!matchesCurrentBinding(chatId, ownerOpenId)) {
            log.warn("拒绝非绑定本人私聊查询研究进度 openId={} chatId={}",
                    LogSanitizer.maskId(ownerOpenId), LogSanitizer.maskId(chatId));
            return null;
        }
        List<StudyJob> jobs = store.listRecent(chatId, ownerOpenId, PROGRESS_LIMIT);
        if (jobs.isEmpty()) {
            return "最近没有研究任务。";
        }
        StringBuilder out = new StringBuilder("**最近研究进度**");
        for (StudyJob job : jobs) {
            out.append("\n- 编号 `").append(job.shortId()).append("` · ").append(describeStatus(job))
                    .append(" · 创建 ").append(formatTime(job.createdAtMs()));
            if (job.finishedAtMs() != null) {
                out.append(" · 结束 ").append(formatTime(job.finishedAtMs()));
            }
            if (job.resultModel() != null && !job.resultModel().isBlank()) {
                out.append(" · ").append(ReplyModelMiddleware.goLabel(job.resultModel()));
            }
            out.append(" · ").append(LogSanitizer.preview(job.idea(), 28));
        }
        return out.toString();
    }

    /** 单机每分钟兜底轮询：自动接管重启遗留的待执行、过期租约与待重发任务。 */
    @Scheduled(fixedDelayString = "${feishu.study.poll-ms:60000}",
               initialDelayString = "${feishu.study.initial-delay-ms:5000}")
    public void scheduledPoll() {
        if (!schedulingEnabled || closed.get() || db.isClosed()) {
            return;
        }
        triggerDrainAsync();
    }

    /** 触发后台尽快消费可运行/可发送任务（提交后立即可用，不阻塞消息监听线程）。 */
    public void triggerDrainAsync() {
        if (closed.get() || db.isClosed()) {
            return;
        }
        recheck.set(true);
        if (draining.compareAndSet(false, true)) {
            workerExecutor.submit(this::drainLoop);
        }
    }

    /** 同步处理一条当前绑定会话的可执行或可发送任务；返回 true 表示本轮实际处理了任务。 */
    public boolean processNext() {
        if (closed.get() || db.isClosed()) {
            return false;
        }
        String boundChat = credentials.boundChatId();
        String boundOwner = credentials.ownerOpenId();
        if (boundChat == null || boundOwner == null || !accessGuard.isAllowed(boundOwner)) {
            return false;
        }
        long now = clock.millis();
        Optional<StudyJob> claimed = store.claimNext(
                workerId, boundChat, boundOwner, now,
                runLeaseDuration.toMillis(), sendLeaseDuration.toMillis(),
                LEASE_EXHAUSTED_NOTICE);
        if (claimed.isEmpty()) {
            return false;
        }
        StudyJob job = claimed.get();
        if (job.status() == Status.RUNNING) {
            executeRunning(job);
        } else if (job.status() == Status.SENDING) {
            executeSending(job);
        }
        return true;
    }

    private void drainLoop() {
        try {
            recheck.set(false);
            while (!closed.get() && !db.isClosed() && processNext()) {
                // 排空当前就绪的任务
            }
        } catch (RuntimeException e) {
            log.warn("研究任务后台轮询异常 err={}", e.getClass().getSimpleName());
        } finally {
            draining.set(false);
            if (recheck.get()) triggerDrainAsync();
        }
    }

    private void executeRunning(StudyJob job) {
        if (!matchesCurrentBinding(job.chatId(), job.ownerOpenId())) {
            log.warn("绑定会话已变化，中止执行研究任务 jobId={}", job.jobId());
            return;
        }
        emitEvent(job, "TOOL_CALL_DETAIL", "START", "quant_study",
                "job=" + job.shortId() + " attempt=" + job.runAttempts() + "/" + job.maxRunAttempts());
        log.info("开始执行研究任务 jobId={} epoch={} attempt={}/{}",
                job.jobId(), job.leaseEpoch(), job.runAttempts(), job.maxRunAttempts());

        ScheduledFuture<?> heartbeat = startRunLeaseHeartbeat(job);
        QuantResearchTool.StudyReply reply;
        try (var ignored = sender.typing(job.messageId())) {
            reply = studyRunner.run(job.idea(), job.jobId());
        } catch (Exception e) {
            handleRunFailure(job, e);
            return;
        } finally {
            cancelQuietly(heartbeat);
        }

        if (reply == null || reply.text() == null || reply.text().isBlank()
                || reply.model() == null || !reply.model().matches("[A-Za-z0-9._-]{1,80}")) {
            handleRunFailure(job, new IllegalStateException("invalid study reply"));
            return;
        }

        String formatted = ReplyModelMiddleware.formatGo(reply.model(), reply.text());
        long now = clock.millis();
        Optional<StudyJob> saved = store.saveResultForDelivery(
                job.jobId(), job.leaseEpoch(), reply.model(), formatted,
                now + sendLeaseDuration.toMillis(), now);
        if (saved.isEmpty()) {
            log.warn("研究结果写回被过期租约隔离 jobId={} epoch={}", job.jobId(), job.leaseEpoch());
            return;
        }
        emitEvent(job, "TOOL_CALL_DETAIL", "SUCCESS", "quant_study",
                "job=" + job.shortId() + " model=" + reply.model());
        executeSending(saved.get());
    }

    private void handleRunFailure(StudyJob job, Exception failure) {
        if (failure instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            log.info("研究任务执行被中断，等待租约过期后接管 jobId={}", job.jobId());
            return;
        }
        boolean retryable;
        String errorCode;
        String userNotice;
        if (failure instanceof QuantResearchTool.StudyException se) {
            retryable = se.retryable();
            errorCode = retryable ? "TRANSIENT_STUDY_ERROR" : "NON_RETRYABLE_STUDY_ERROR";
            userNotice = retryable ? RETRY_EXHAUSTED_NOTICE : NON_RETRYABLE_NOTICE;
        } else if (failure instanceof IOException) {
            retryable = true;
            errorCode = "STUDY_IO_ERROR";
            userNotice = RETRY_EXHAUSTED_NOTICE;
        } else {
            retryable = false;
            errorCode = "INTERNAL_ERROR";
            userNotice = INTERNAL_ERROR_NOTICE;
        }

        if (closed.get() && retryable) {
            log.info("停机过程中遇到临时研究异常，留待重启接管 jobId={}", job.jobId());
            return;
        }

        log.warn("研究任务执行失败 jobId={} epoch={} attempt={}/{} retryable={} code={} detail={}",
                job.jobId(), job.leaseEpoch(), job.runAttempts(), job.maxRunAttempts(),
                retryable, errorCode, LogSanitizer.preview(failure.getMessage(), 120));
        emitEvent(job, "TOOL_CALL_DETAIL", "FAILED", "quant_study",
                "job=" + job.shortId() + " code=" + errorCode);

        long now = clock.millis();
        if (retryable && job.runAttempts() < job.maxRunAttempts()) {
            long delayMs = runRetryDelay.toMillis() * Math.max(1, job.runAttempts());
            boolean rescheduled = store.scheduleRunRetry(
                    job.jobId(), job.leaseEpoch(), now + delayMs, errorCode, now);
            if (!rescheduled) {
                log.warn("研究任务重试写回被过期租约隔离 jobId={} epoch={}", job.jobId(), job.leaseEpoch());
            }
            return;
        }

        Optional<StudyJob> readyNotice = store.saveFailureForDelivery(
                job.jobId(), job.leaseEpoch(), userNotice, errorCode,
                now + sendLeaseDuration.toMillis(), now);
        if (readyNotice.isEmpty()) {
            log.warn("研究失败通知写回被过期租约隔离 jobId={} epoch={}", job.jobId(), job.leaseEpoch());
            return;
        }
        executeSending(readyNotice.get());
    }

    private void executeSending(StudyJob job) {
        if (!matchesCurrentBinding(job.chatId(), job.ownerOpenId())) {
            log.warn("绑定会话已变化，禁止发送研究消息 jobId={} targetChat={}",
                    job.jobId(), LogSanitizer.maskId(job.chatId()));
            return;
        }
        String outgoing = job.outgoingText();
        if (outgoing == null || outgoing.isBlank()) {
            outgoing = INTERNAL_ERROR_NOTICE;
        }
        try {
            sender.sendText(job.chatId(), outgoing, job.deliveryUuid());
        } catch (Exception e) {
            log.warn("研究消息发送失败 jobId={} epoch={} sendAttempt={}/{} err={}",
                    job.jobId(), job.leaseEpoch(), job.sendAttempts(), job.maxSendAttempts(),
                    e.getClass().getSimpleName());
            long now = clock.millis();
            long nextRetryMs = now + sendRetryDelay.toMillis() * Math.max(1, job.sendAttempts());
            boolean updated = store.recordDeliveryFailure(
                    job.jobId(), job.leaseEpoch(), job.sendAttempts(), job.maxSendAttempts(), nextRetryMs, now);
            if (!updated) {
                log.warn("发送失败写回被过期租约隔离 jobId={} epoch={}", job.jobId(), job.leaseEpoch());
            } else {
                emitEvent(job, "MESSAGE_SENT", "FAILED", "feishu",
                        "job=" + job.shortId() + " sendAttempt=" + job.sendAttempts());
            }
            return;
        }
        long now = clock.millis();
        boolean marked = store.markDelivered(job.jobId(), job.leaseEpoch(), job.isSucceededResult(), now);
        if (!marked) {
            log.warn("发送完成写回被过期租约隔离 jobId={} epoch={}", job.jobId(), job.leaseEpoch());
            return;
        }
        emitEvent(job, "MESSAGE_SENT", "OK", "feishu",
                "job=" + job.shortId() + " status=" + (job.isSucceededResult() ? "DONE" : "FAILED"));
        log.info("研究任务消息已投递 jobId={} finalStatus={} sendAttempts={}",
                job.jobId(), job.isSucceededResult() ? Status.DONE : Status.FAILED, job.sendAttempts());
    }

    private ScheduledFuture<?> startRunLeaseHeartbeat(StudyJob job) {
        long leaseMs = runLeaseDuration.toMillis();
        if (leaseMs <= 0L || closed.get()) {
            return null;
        }
        long intervalMs = Math.max(50L, leaseMs / 3L);
        return heartbeatScheduler.scheduleAtFixedRate(() -> {
            if (closed.get() || db.isClosed()) {
                return;
            }
            try {
                long now = clock.millis();
                boolean renewed = store.renewRunLease(job.jobId(), job.leaseEpoch(), workerId, now + leaseMs, now);
                if (!renewed) {
                    log.warn("研究任务续租未命中（租约已被接管） jobId={} epoch={}", job.jobId(), job.leaseEpoch());
                }
            } catch (RuntimeException e) {
                log.warn("研究任务续租异常 jobId={} err={}", job.jobId(), e.getClass().getSimpleName());
            }
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    private static void cancelQuietly(ScheduledFuture<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    private boolean matchesCurrentBinding(String chatId, String ownerOpenId) {
        String boundChat = credentials.boundChatId();
        String boundOwner = credentials.ownerOpenId();
        return boundChat != null
                && boundOwner != null
                && boundChat.equals(chatId)
                && boundOwner.equals(ownerOpenId)
                && accessGuard.isAllowed(ownerOpenId);
    }

    private String describeStatus(StudyJob job) {
        return switch (job.status()) {
            case QUEUED -> job.runAttempts() == 0
                    ? "排队中"
                    : "等待重试（已完成 " + job.runAttempts() + "/" + job.maxRunAttempts() + " 次）";
            case RUNNING -> "执行中（第 " + job.runAttempts() + "/" + job.maxRunAttempts() + " 次）";
            case READY_TO_SEND -> job.isSucceededResult()
                    ? "研究已完成，待重发结果（发送 " + job.sendAttempts() + "/" + job.maxSendAttempts() + " 次）"
                    : "研究失败，待重发通知（发送 " + job.sendAttempts() + "/" + job.maxSendAttempts() + " 次）";
            case SENDING -> job.isSucceededResult() ? "研究已完成，发送结果中" : "研究失败，发送通知中";
            case DONE -> "已完成并已发送";
            case FAILED -> "已失败（已通知）";
            case SEND_FAILED -> job.isSucceededResult()
                    ? "研究已完成，但结果发送失败（可在工作台查看）"
                    : "已失败（通知发送失败）";
        };
    }

    private static String formatTime(long epochMs) {
        return SHORT_TS.format(Instant.ofEpochMilli(epochMs));
    }

    private void emitEvent(StudyJob job, String type, String status, String name, String summary) {
        emitRawEvent(job.chatId(), job.messageId(), type, status, name, summary);
    }

    private void emitRawEvent(String chatId, String messageId, String type, String status, String name, String summary) {
        if (eventStore == null) {
            return;
        }
        try {
            RuntimeContext ctx = eventStore.newContext("study:" + chatId, messageId);
            eventStore.appEvent(ctx, type, status, name, summary);
        } catch (RuntimeException e) {
            log.debug("记录研究任务事件失败: {}", e.getClass().getSimpleName());
        }
    }

    static String stableJobId(String chatId, String messageId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((chatId + "|" + messageId).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    static String stableDeliveryUuid(String jobId) {
        return UUID.nameUUIDFromBytes(("study-job-result:" + jobId).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String stableAckUuid(String jobId) {
        return UUID.nameUUIDFromBytes(("study-job-ack:" + jobId).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String stableRejectUuid(String messageId) {
        return UUID.nameUUIDFromBytes(("study-job-reject:" + messageId).getBytes(StandardCharsets.UTF_8)).toString();
    }

    @PreDestroy
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        heartbeatScheduler.shutdownNow();
        workerExecutor.shutdown();
        try {
            if (!workerExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                workerExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            workerExecutor.shutdownNow();
        }
    }

    @FunctionalInterface
    public interface StudyRunner {
        QuantResearchTool.StudyReply run(String idea, String jobId) throws Exception;
    }

    public enum SubmitOutcome {
        ACCEPTED,
        DUPLICATE,
        REJECTED,
        UNAUTHORIZED
    }

    public record SubmitResult(SubmitOutcome outcome, StudyJob job, String replyText, String replyUuid) {
        static SubmitResult accepted(StudyJob job, String replyText, String replyUuid) {
            return new SubmitResult(SubmitOutcome.ACCEPTED, job, replyText, replyUuid);
        }

        static SubmitResult duplicate(StudyJob job) {
            return new SubmitResult(SubmitOutcome.DUPLICATE, job, null, null);
        }

        static SubmitResult rejected(String replyText, String replyUuid) {
            return new SubmitResult(SubmitOutcome.REJECTED, null, replyText, replyUuid);
        }

        static SubmitResult unauthorized() {
            return new SubmitResult(SubmitOutcome.UNAUTHORIZED, null, null, null);
        }
    }
}
