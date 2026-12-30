package com.chinazhouwy.feishubot.messaging;

import com.chinazhouwy.feishubot.bot.AiReplyService;
import com.chinazhouwy.feishubot.monitor.AgentEventStore;
import com.chinazhouwy.feishubot.monitor.LogSanitizer;
import com.lark.oapi.event.EventDispatcher;
import com.lark.oapi.service.im.ImService;
import com.lark.oapi.service.im.v1.model.EventMessage;
import com.lark.oapi.service.im.v1.model.EventSender;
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
    private final boolean wsEnabled;
    private final ExecutorService workers;
    private final com.lark.oapi.ws.Client wsClient;

    @Autowired
    public FeishuBotListener(AppCredentials credentials,
                             FeishuSender sender,
                             AiReplyService aiReplyService,
                             AgentEventStore eventStore,
                             FeishuMessageDedupStore dedupStore,
                             FeishuAccessGuard accessGuard,
                             @Value("${feishu.ws.enabled:true}") boolean wsEnabled) {
        this.credentials = credentials;
        this.sender = sender;
        this.aiReplyService = aiReplyService;
        this.eventStore = eventStore;
        this.dedupStore = dedupStore;
        this.accessGuard = accessGuard;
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
                .onP2MessageReadV1(new ImService.P2MessageReadV1Handler() {
                    @Override
                    public void handle(P2MessageReadV1 event) {
                        // 已读回执无需处理，静默消费避免 SDK 打印未注册处理器告警。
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
            if (!dedupStore.tryClaim(messageId, chatId)) {
                log.info("忽略重复投递的飞书消息 messageId={} chatId={}", messageId, LogSanitizer.maskId(chatId));
                return;
            }

            log.info("收到飞书文本消息 messageId={} chatId={} openId={} chatType={} len={}",
                    messageId, LogSanitizer.maskId(chatId), LogSanitizer.maskId(openId),
                    message.getChatType(), text.length());
            if (log.isDebugEnabled()) {
                log.debug("消息脱敏预览 messageId={} preview={}", messageId, LogSanitizer.preview(text, 120));
            }

            long start = System.nanoTime();
            var traceContext = aiReplyService.newContext(chatId, messageId);
            eventStore.appEvent(traceContext, "MESSAGE_RECEIVED", "START", "feishu", LogSanitizer.preview(text, 120));
            String answer = aiReplyService.reply(chatId, text, traceContext);
            long latencyMs = (System.nanoTime() - start) / 1_000_000;
            log.info("AI 回复完成 messageId={} chatId={} elapsedMs={} replyLen={}",
                    messageId, LogSanitizer.maskId(chatId), latencyMs, answer == null ? 0 : answer.length());
            sender.sendText(chatId, answer);
            eventStore.appEvent(traceContext, "MESSAGE_SENT", "OK", "feishu", LogSanitizer.preview(answer, 120));
            if ("p2p".equals(message.getChatType())) {
                aiReplyService.recordCompletedReply(chatId, text, answer, traceContext);
            }
        } catch (Exception e) {
            log.error("处理飞书消息失败: {}", LogSanitizer.redactSecrets(e.getMessage()), e);
        }
    }
}
