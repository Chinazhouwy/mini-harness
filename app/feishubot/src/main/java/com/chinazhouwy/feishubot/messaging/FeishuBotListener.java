package com.chinazhouwy.feishubot.messaging;

import com.chinazhouwy.feishubot.ProjectPaths;
import com.chinazhouwy.feishubot.bot.PortfolioReview;
import com.chinazhouwy.feishubot.bot.AiReplyService;
import com.chinazhouwy.feishubot.bot.ReplyModelMiddleware;
import com.chinazhouwy.feishubot.tool.GeminiIntent;
import com.chinazhouwy.feishubot.tool.GeminiIntent.Kind;
import com.chinazhouwy.feishubot.tool.QuantResearchTool;
import com.chinazhouwy.feishubot.monitor.AgentEventStore;
import com.chinazhouwy.feishubot.monitor.LogSanitizer;
import com.chinazhouwy.feishubot.reminder.MarketObservationService;
import com.chinazhouwy.feishubot.reminder.ReminderControlPolicy;
import com.chinazhouwy.feishubot.study.StudyJobService;
import com.lark.oapi.event.EventDispatcher;
import com.lark.oapi.event.cardcallback.P2CardActionTriggerHandler;
import com.lark.oapi.event.cardcallback.model.CallBackAction;
import com.lark.oapi.event.cardcallback.model.CallBackContext;
import com.lark.oapi.event.cardcallback.model.CallBackOperator;
import com.lark.oapi.event.cardcallback.model.CallBackToast;
import com.lark.oapi.event.cardcallback.model.P2CardActionTrigger;
import com.lark.oapi.event.cardcallback.model.P2CardActionTriggerData;
import com.lark.oapi.event.cardcallback.model.P2CardActionTriggerResponse;
import com.lark.oapi.service.im.ImService;
import com.lark.oapi.service.im.v1.model.EventMessage;
import com.lark.oapi.service.im.v1.model.EventSender;
import com.lark.oapi.service.im.v1.model.P2ChatAccessEventBotP2pChatEnteredV1;
import com.lark.oapi.service.im.v1.model.P2MessageReadV1;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.lark.oapi.service.im.v1.model.UserId;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 飞书长连接入口：接入白名单守卫、SQLite message_id 幂等去重、日志脱敏与优雅停机。
 * SDK 回调立即将消息提交至 Java 21 虚拟线程执行，避免阻塞飞书心跳线程。
 */
@Component
public class FeishuBotListener {
    private static final Logger log = LoggerFactory.getLogger(FeishuBotListener.class);

    private final AppCredentials credentials;
    private final FeishuSender sender;
    private final AiReplyService aiReplyService;
    private final AgentEventStore eventStore;
    private final FeishuMessageDedupStore dedupStore;
    private final FeishuAccessGuard accessGuard;
    private final MarketObservationService observationService;
    private final PortfolioReview review;
    private final StudyJobService studyJobService;
    private final GeminiIntent intentRouter;
    private final boolean wsEnabled;
    private final ExecutorService workers;
    private final com.lark.oapi.ws.Client wsClient;

    public FeishuBotListener(AppCredentials credentials,
                             FeishuSender sender,
                             AiReplyService aiReplyService,
                             AgentEventStore eventStore,
                             FeishuMessageDedupStore dedupStore,
                             FeishuAccessGuard accessGuard,
                             boolean wsEnabled) {
        this(credentials, sender, aiReplyService, eventStore, dedupStore, accessGuard, null, null, null, null, wsEnabled);
    }

    public FeishuBotListener(AppCredentials credentials,
                             FeishuSender sender,
                             AiReplyService aiReplyService,
                             AgentEventStore eventStore,
                             FeishuMessageDedupStore dedupStore,
                             FeishuAccessGuard accessGuard,
                             MarketObservationService observationService,
                             PortfolioReview review,
                             boolean wsEnabled) {
        this(credentials, sender, aiReplyService, eventStore, dedupStore, accessGuard,
                observationService, review, null, null, wsEnabled);
    }

    @Autowired
    public FeishuBotListener(AppCredentials credentials,
                             FeishuSender sender,
                             AiReplyService aiReplyService,
                             AgentEventStore eventStore,
                             FeishuMessageDedupStore dedupStore,
                             FeishuAccessGuard accessGuard,
                             MarketObservationService observationService,
                             PortfolioReview review,
                             StudyJobService studyJobService,
                             GeminiIntent intentRouter,
                             @Value("${feishu.ws.enabled:true}") boolean wsEnabled) {
        this.credentials = credentials;
        this.sender = sender;
        this.aiReplyService = aiReplyService;
        this.eventStore = eventStore;
        this.dedupStore = dedupStore;
        this.accessGuard = accessGuard;
        this.observationService = observationService;
        this.review = review;
        this.studyJobService = studyJobService;
        this.intentRouter = intentRouter;
        this.wsEnabled = wsEnabled;

        ThreadFactory workerFactory = Thread.ofVirtual().name("feishu-ai-worker-", 0).factory();
        this.workers = Executors.newThreadPerTaskExecutor(workerFactory);

        EventDispatcher dispatcher = EventDispatcher.newBuilder("", "")
                .onP2MessageReceiveV1(new ImService.P2MessageReceiveV1Handler() {
                    @Override
                    public void handle(P2MessageReceiveV1 event) {
                        workers.submit(() -> handleMessage(event));
                    }
                })
                .onP2ChatAccessEventBotP2pChatEnteredV1(new ImService.P2ChatAccessEventBotP2pChatEnteredV1Handler() {
                    @Override
                    public void handle(P2ChatAccessEventBotP2pChatEnteredV1 event) {
                        // 打开会话不代表发送消息，不触发模型、提醒或回测。
                    }
                })
                .onP2MessageReadV1(new ImService.P2MessageReadV1Handler() {
                    @Override
                    public void handle(P2MessageReadV1 event) {
                        // 已读回执无需处理，静默消费避免 SDK 打印未注册处理器告警。
                    }
                })
                .onP2CardActionTrigger(new P2CardActionTriggerHandler() {
                    @Override
                    public P2CardActionTriggerResponse handle(P2CardActionTrigger event) {
                        return handleCardAction(event);
                    }
                })
                .build();
        this.wsClient = wsEnabled
                ? new com.lark.oapi.ws.Client.Builder(credentials.appId(), credentials.appSecret())
                        .eventHandler(dispatcher)
                        .build()
                : null;
    }

    @PostConstruct
    public void start() {
        if (!wsEnabled || wsClient == null) {
            log.info("飞书长连接已通过 feishu.ws.enabled=false 禁用");
            return;
        }
        wsClient.start();
        log.info("飞书长连接已启动 appId={} allowlistRestricted={}",
                LogSanitizer.maskId(credentials.appId()), accessGuard.isRestricted());
    }

    @PreDestroy
    public void stop() {
        if (wsClient != null) {
            wsClient.close();
        }
        workers.shutdown();
        try {
            if (!workers.awaitTermination(30, TimeUnit.SECONDS)) {
                log.warn("等待在途消息处理超时，强制中断剩余工作线程");
                workers.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            workers.shutdownNow();
        }
        log.info("飞书长连接已优雅关闭");
    }

    /** 处理单条飞书消息（包级可见便于离线单元测试直接验证去重、白名单与脱敏链路）。 */
    void handleMessage(P2MessageReceiveV1 event) {
        try {
            if (event == null || event.getEvent() == null) {
                return;
            }
            EventMessage message = event.getEvent().getMessage();
            EventSender eventSender = event.getEvent().getSender();
            if (message == null) {
                return;
            }
            UserId ids = eventSender == null ? null : eventSender.getSenderId();
            String openId = ids == null ? null : ids.getOpenId();
            String messageId = message.getMessageId();
            String chatId = message.getChatId();

            if (credentials.boundChatId() != null &&
                    (!credentials.boundChatId().equals(chatId) || !"p2p".equals(message.getChatType()))) {
                log.warn("忽略非绑定私聊消息");
                return;
            }
            if (!accessGuard.isAllowed(openId)) {
                log.warn("拒绝未授权发送者 openId={} chatId={} messageId={}",
                        LogSanitizer.maskId(openId), LogSanitizer.maskId(chatId), messageId);
                return;
            }
            if (!FeishuMessageCodec.isSupportedMessageType(message.getMessageType())) {
                log.info("忽略暂不支持的消息类型 type={} messageId={}", message.getMessageType(), messageId);
                return;
            }
            String text = FeishuMessageCodec.extractMessageText(message.getMessageType(), message.getContent());
            if (text == null || text.isBlank() || chatId == null || chatId.isBlank()) {
                return;
            }
            // 直接研究使用任务表唯一键去重，避免先写去重表、崩溃后再也无法登记任务。
            boolean directStudy = isStudyRequest(text);
            boolean durableStudy = studyJobService != null && credentials.boundChatId() != null
                    && !PortfolioLedger.accepts(text.strip()) && directStudy;
            if (!durableStudy && !dedupStore.tryClaim(messageId, chatId)) {
                log.info("忽略重复投递的飞书消息 messageId={} chatId={}", messageId, LogSanitizer.maskId(chatId));
                return;
            }

            if (PortfolioLedger.accepts(text.strip())) {
                if (credentials.boundChatId() == null || openId == null || !openId.equals(credentials.ownerOpenId())) return;
                var ledger = new PortfolioLedger(ProjectPaths.home().resolve("data/portfolio.db"));
                try {
                    String command = text.strip();
                    if (PortfolioLedger.isReview(command)) {
                        var report = ledger.report(command);
                        String answer;
                        try (var ignored = sender.typing(messageId)) {
                            answer = report.bands().isEmpty() ? "" : review.review(report.bands()) + "\n\n";
                        } catch (RuntimeException e) {
                            log.warn("匿名持仓分析未完成 {}", e.getClass().getSimpleName());
                            answer = "AI 分析失败，以下仅为账本统计。\n";
                        }
                        sender.sendText(chatId, answer + report.facts());
                    } else {
                        sender.sendText(chatId, ledger.reply(command));
                    }
                } catch (java.sql.SQLException e) {
                    log.error("个人账本访问失败，SQLite 错误码 {}", e.getErrorCode());
                    sender.sendText(chatId, "账本访问失败，请先查账核对，再尝试登记。");
                }
                return;
            }

            log.info("收到飞书文本消息 messageId={} chatId={} openId={} chatType={} len={}",
                    messageId, LogSanitizer.maskId(chatId), LogSanitizer.maskId(openId),
                    message.getChatType(), text.length());
            if (log.isDebugEnabled() && !StudyJobService.containsSensitiveAccountInput(text)) {
                log.debug("消息脱敏预览 messageId={} preview={}", messageId, LogSanitizer.preview(text, 120));
            }

            // 纯提醒控制/反馈词（如「暂停提醒」「继续提醒」「已成交」「部分成交」「没操作」）直接确定性落库，零模型调用。
            if (observationService != null && ReminderControlPolicy.isDirectControlReply(text)) {
                String confirmation = observationService.handleTextControl(messageId, chatId, text);
                sender.sendText(chatId, confirmation);
                log.info("已确定性处理提醒控制指令 messageId={} mode={}", messageId, ReminderControlPolicy.replyMode(text));
                return;
            }

            boolean status = StudyJobService.isStatusQuery(text);
            Kind intent = Kind.CHAT;
            boolean classified = false;
            if (intentRouter != null && !directStudy && !status
                    && isBoundOwnerPrivateChat(chatId, message.getChatType(), openId)) {
                if (StudyJobService.containsSensitiveAccountInput(text)) {
                    sender.sendText(chatId, "含疑似个人信息，未转发模型。查账请发「最新持仓」，公开研究请去掉账户和个人明细。");
                    return;
                }
                if (text.length() > 10000) {
                    sender.sendText(chatId, "消息超过 10000 字，请精简后重发。");
                    return;
                }
                try (var ignored = sender.typing(messageId)) {
                    intent = intentRouter.classify(text);
                }
                classified = true;
                log.info("飞书意图 messageId={} intent={}", messageId, intent);
                if (GeminiIntent.isChannelCheck(text)) {
                    sender.sendText(chatId, GeminiIntent.channelReport(intent));
                    return;
                }
                if (intent == Kind.UNAVAILABLE && (hasEtfCode(text)
                        || text.matches("(?s).*(研究|回测|验证|试试|试跑|策略|进度|继续).*"))) {
                    sender.sendText(chatId, "暂时无法识别意图，未新建任务。可发「研究进度」或「自定义回测 + ETF代码和规则」。");
                    return;
                }
            }
            if (credentials.boundChatId() != null && (status || intent == Kind.STATUS)) {
                if (!isBoundOwnerPrivateChat(chatId, message.getChatType(), openId)) {
                    log.warn("拒绝非绑定本人私聊查询研究进度 openId={} chatId={}",
                            LogSanitizer.maskId(openId), LogSanitizer.maskId(chatId));
                    return;
                }
                if (studyJobService != null) {
                    String progress = studyJobService.formatProgress(chatId, openId);
                    if (progress != null) {
                        sender.sendText(chatId, progress);
                    }
                    return;
                }
            }

            // R-011：仅已绑定本人私聊的直接研究路径改为异步持久任务；普通聊天、持仓与定时不动。
            boolean study = credentials.boundChatId() != null && (directStudy
                    || (intent == Kind.BACKTEST && hasEtfCode(text) && !discussionOnly(text)));
            if (study) {
                if (!isBoundOwnerPrivateChat(chatId, message.getChatType(), openId)) {
                    log.warn("拒绝非绑定本人私聊发起直接研究 openId={} chatId={}",
                            LogSanitizer.maskId(openId), LogSanitizer.maskId(chatId));
                    return;
                }
                if (studyJobService != null) {
                    studyJobService.handleInboundStudy(messageId, chatId, openId, text);
                    return;
                }
                if (StudyJobService.containsSensitiveAccountInput(text)) {
                    sender.sendText(chatId, "检测到疑似个人账户、持仓或敏感信息，已拒绝作为公开策略研究提交。个人持仓请使用账本命令，公开研究请仅描述公开标的与规则。");
                    return;
                }
            }

            long start = System.nanoTime();
            var traceContext = aiReplyService.newContext(chatId, messageId);
            if (classified) {
                traceContext.put(Kind.class, intent);
                if (text.matches("(?is).*(审核|送审|复核|独立评审).*")) {
                    traceContext.put("research.reviewRequired", true);
                }
                eventStore.appEvent(traceContext, "INTENT_CLASSIFIED", intent == Kind.UNAVAILABLE ? "FAILED" : "OK",
                        "gemini-helium-high", intent.name());
            }
            eventStore.appEvent(traceContext, "MESSAGE_RECEIVED", "START", "feishu", LogSanitizer.preview(text, 120));
            String answer;
            try (var ignored = sender.typing(messageId)) {
                if (study) {
                    eventStore.appEvent(traceContext, "TOOL_CALL_DETAIL", "START", "quant_study", "公开策略研究");
                    try {
                        var result = QuantResearchTool.runStudy(text);
                        answer = result.text();
                        ReplyModelMiddleware.recordGo(traceContext, result.model());
                        eventStore.appEvent(traceContext, "TOOL_CALL_DETAIL", "SUCCESS", "quant_study", "回测已保存");
                    } catch (java.io.IOException e) {
                        log.warn("直接研究失败 messageId={} err={}", messageId, LogSanitizer.preview(e.getMessage(), 120));
                        answer = "研究未完成，未换用其他策略。";
                        eventStore.appEvent(traceContext, "TOOL_CALL_DETAIL", "FAILED", "quant_study", answer);
                    }
                } else {
                    String request = switch (intent) {
                        case EXPLORE -> "查证公开资料。量化假设用 quant_review 审核，获准后可在沙箱检验并保存反证，不启动正式任务。用户原话：\n" + text;
                        case FOLLOWUP -> "承接已有上下文。若是继续研究，主动送审、验证并保存，不重复登记已有任务。用户原话：\n" + text;
                        case BACKTEST -> "只讨论方案，不启动回测。若缺标的或规则，指出缺失项。用户原话：\n" + text;
                        default -> text;
                    };
                    answer = aiReplyService.reply(chatId, request, traceContext);
                }
            } catch (RuntimeException failure) {
                Throwable cause = failure;
                while (cause.getCause() != null && !(cause instanceof java.util.concurrent.TimeoutException)) {
                    cause = cause.getCause();
                }
                String notice = cause instanceof java.util.concurrent.TimeoutException
                        ? "⏱ 本轮处理超时，已停止，未重跑整轮。"
                        : "本轮处理失败，已停止，未重跑整轮。";
                log.warn("飞书回合异常结束 {}", failure.getClass().getSimpleName());
                sender.sendText(chatId, notice);
                eventStore.appEvent(traceContext, "MESSAGE_SENT", "OK", "feishu", notice);
                return;
            }
            long latencyMs = (System.nanoTime() - start) / 1_000_000;
            log.info("AI 回复完成 messageId={} chatId={} elapsedMs={} replyLen={}",
                    messageId, LogSanitizer.maskId(chatId), latencyMs, answer == null ? 0 : answer.length());
            String outgoing = ReplyModelMiddleware.format(traceContext, answer);
            sender.sendText(chatId, outgoing);
            eventStore.appEvent(traceContext, "MESSAGE_SENT", "OK", "feishu", LogSanitizer.preview(outgoing, 120));
            if (!study && "p2p".equals(message.getChatType())) {
                aiReplyService.recordCompletedReply(chatId, text, answer, traceContext);
            }
        } catch (Exception e) {
            log.error("处理飞书消息失败: {}", LogSanitizer.redactSecrets(e.getMessage()), e);
        }
    }

    private boolean isBoundOwnerPrivateChat(String chatId, String chatType, String openId) {
        return credentials.boundChatId() != null
                && credentials.ownerOpenId() != null
                && credentials.boundChatId().equals(chatId)
                && "p2p".equals(chatType)
                && credentials.ownerOpenId().equals(openId);
    }

    private static boolean hasEtfCode(String text) {
        return text.matches("(?s).*(?<![0-9])[0-9]{6}(?![0-9]).*");
    }

    private static boolean discussionOnly(String text) {
        return text.matches("(?s).*((?:不要|不用|(?<!分)别|不想|无需|不做|先不|不跑|不必).{0,8}(?:回测|试跑|验证|研究|测试|执行|跑)|只讨论|只讲|仅讨论|只聊|举例|暂停|取消).*");
    }

    static boolean isStudyRequest(String text) {
        if (discussionOnly(text) || !hasEtfCode(text)) return false;
        String request = text.strip();
        return request.startsWith("自主研究") || request.startsWith("自定义回测")
                || (request.contains("回测方案")
                    && (request.contains("试试") || request.contains("帮我") || request.contains("执行")));
    }

    /** 处理飞书卡片按钮回调（card.action.trigger），返回 Toast 提示并将反馈持久化到 SQLite。 */
    P2CardActionTriggerResponse handleCardAction(P2CardActionTrigger event) {
        P2CardActionTriggerResponse response = new P2CardActionTriggerResponse();
        CallBackToast toast = new CallBackToast();
        if (observationService == null || event == null || event.getEvent() == null) {
            toast.setType("warning");
            toast.setContent("提醒交互服务未启用");
            response.setToast(toast);
            return response;
        }
        P2CardActionTriggerData data = event.getEvent();
        CallBackOperator operator = data.getOperator();
        CallBackContext context = data.getContext();
        CallBackAction action = data.getAction();
        String openId = operator == null ? null : operator.getOpenId();
        String chatId = context == null ? null : context.getOpenChatId();
        String messageId = context == null ? null : context.getOpenMessageId();
        String eventId = event.getHeader() == null ? null : event.getHeader().getEventId();
        if (!accessGuard.isAllowed(openId)) {
            log.warn("拒绝未授权卡片回调 openId={} chatId={}", LogSanitizer.maskId(openId), LogSanitizer.maskId(chatId));
            toast.setType("error");
            toast.setContent("非本人私聊回调，已拒绝");
            response.setToast(toast);
            return response;
        }
        var result = observationService.handleCardAction(
                openId, chatId, messageId, eventId,
                action == null ? null : action.getValue(),
                action == null ? null : action.getFormValue());
        toast.setType(result.toastType());
        toast.setContent(result.toastContent());
        response.setToast(toast);
        log.info("处理飞书卡片回调 eventId={} chatId={} toastType={}",
                eventId, LogSanitizer.maskId(chatId), result.toastType());
        return response;
    }
}
