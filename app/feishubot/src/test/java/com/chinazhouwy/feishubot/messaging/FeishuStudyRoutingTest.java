package com.chinazhouwy.feishubot.messaging;

import com.chinazhouwy.feishubot.bot.AiReplyService;
import com.chinazhouwy.feishubot.monitor.AgentEventStore;
import com.chinazhouwy.feishubot.persistence.SqliteDatabase;
import com.chinazhouwy.feishubot.study.StudyJobService;
import com.chinazhouwy.feishubot.tool.GeminiIntent;
import com.chinazhouwy.feishubot.tool.GeminiIntent.Kind;
import com.chinazhouwy.feishubot.tool.QuantResearchTool.StudyReply;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lark.oapi.service.im.v1.model.EventMessage;
import com.lark.oapi.service.im.v1.model.EventSender;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.lark.oapi.service.im.v1.model.UserId;
import io.agentscope.core.agent.RuntimeContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证 FeishuBotListener 仅将已绑定本人私聊的直接研究改为异步任务，并支持“研究进度”，不影响普通聊天与权限边界。 */
class FeishuStudyRoutingTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String OWNER = "ou_owner_route";
    private static final String CHAT = "oc_bound_route";
    private static final AppCredentials BOUND_CREDS = new AppCredentials("cli_r", "sec_r", OWNER, CHAT);

    @TempDir
    Path tempDir;

    @Test
    void boundOwnerStudyUsesAsyncJobAndProgressQueryWhileNormalChatStaysUntouched() throws Exception {
        Path dbFile = tempDir.resolve("routing.db");
        List<SentMsg> sent = new ArrayList<>();
        FeishuSender sender = FeishuSender.withIdempotentDelivery((chatId, text, uuid) -> sent.add(new SentMsg(chatId, text, uuid)));
        AtomicInteger studyRuns = new AtomicInteger();

        try (SqliteDatabase db = new SqliteDatabase(dbFile);
             AgentEventStore eventStore = new AgentEventStore(db, 7);
             StudyJobService studyService = new StudyJobService(
                     db, BOUND_CREDS, new FeishuAccessGuard(Set.of(OWNER)), sender, eventStore,
                     (idea, jobId) -> {
                         studyRuns.incrementAndGet();
                         return new StudyReply("deepseek-v4.1-flash", "**自主研究** 512890 结果已落盘");
                     },
                     Clock.fixed(Instant.ofEpochMilli(1_760_000_000_000L), ZoneOffset.UTC),
                     "route-w", false, false,
                     3, 5, Duration.ofMinutes(2), Duration.ofSeconds(45),
                     Duration.ofSeconds(30), Duration.ofSeconds(30))) {

            AiReplyService aiReply = mock(AiReplyService.class);
            when(aiReply.newContext(anyString(), anyString())).thenAnswer(inv ->
                    eventStore.newContext("main:" + inv.getArgument(0), inv.getArgument(1)));
            when(aiReply.reply(anyString(), anyString(), any(RuntimeContext.class))).thenReturn("普通聊天回复");

            GeminiIntent router = mock(GeminiIntent.class);
            when(router.classify(anyString())).thenReturn(Kind.CHAT);
            FeishuBotListener listener = new FeishuBotListener(
                    BOUND_CREDS, sender, aiReply, eventStore,
                    new FeishuMessageDedupStore(db, 7),
                    new FeishuAccessGuard(Set.of(OWNER)),
                    null, null, studyService, router, false);

            // 1) 发起直接研究 -> 走异步持久任务并立即回执，不调用普通聊天 AI
            P2MessageReceiveV1 studyEvent = messageEvent("om_study_1", CHAT, "p2p", OWNER, "自主研究 512890 60日均线策略");
            // 模拟旧版先占去重记录时中断，重投仍应成功登记一次。
            new FeishuMessageDedupStore(db, 7).tryClaim("om_study_1", CHAT);
            listener.handleMessage(studyEvent);
            listener.handleMessage(studyEvent); // 重复投递被去重忽略

            verify(aiReply, never()).reply(anyString(), anyString(), any());
            assertThat(sent).hasSize(1);
            assertThat(sent.getFirst().text()).contains("已登记研究任务").contains("研究进度");
            assertThat(studyRuns.get()).isZero();

            // 2) 本人查询“研究进度” -> 看到排队中，不调用 AI
            listener.handleMessage(messageEvent("om_prog_1", CHAT, "p2p", OWNER, "研究进度"));
            assertThat(sent).hasSize(2);
            assertThat(sent.get(1).text()).contains("最近研究进度").contains("排队中");
            verify(aiReply, never()).reply(anyString(), anyString(), any());

            // 3) 后台执行并投递结果 -> 含模型标识与稳定 UUID
            assertThat(studyService.processNext()).isTrue();
            assertThat(studyRuns.get()).isEqualTo(1);
            assertThat(sent).hasSize(3);
            assertThat(sent.get(2).text())
                    .startsWith("模型 · OpenCode Go · DeepSeek V4.1 Flash\n──────────\n")
                    .contains("512890 结果已落盘");
            assertThat(sent.get(2).uuid()).isNotBlank();

            // 4) 再次查进度 -> 已完成并已发送
            listener.handleMessage(messageEvent("om_prog_2", CHAT, "p2p", OWNER, "研究进度"));
            assertThat(sent).hasSize(4);
            assertThat(sent.get(3).text()).contains("已完成并已发送");

            // 5) 敏感研究请求被拦截，既不入研究任务也不转给聊天模型
            listener.handleMessage(messageEvent("om_sens_1", CHAT, "p2p", OWNER, "自主研究 用我的支付宝持仓12万回测 512890"));
            assertThat(sent).hasSize(5);
            assertThat(sent.get(4).text()).contains("敏感信息").doesNotContain("支付宝", "12万");
            assertThat(studyService.processNext()).isFalse();
            verify(aiReply, never()).reply(anyString(), anyString(), any());

            // 6) 非本人或非私聊发送研究或查进度：拒绝且不泄露任何信息
            listener.handleMessage(messageEvent("om_bad_1", CHAT, "group", OWNER, "研究进度"));
            listener.handleMessage(messageEvent("om_bad_2", "oc_other", "p2p", OWNER, "自主研究 512890"));
            listener.handleMessage(messageEvent("om_bad_3", CHAT, "p2p", "ou_other", "研究进度"));
            assertThat(sent).hasSize(5);

            verify(router, never()).classify(anyString());
            // 7) 普通聊天完全保持原路径
            listener.handleMessage(messageEvent("om_chat_1", CHAT, "p2p", OWNER, "你好，今天市场怎么样？"));
            verify(aiReply).reply(anyString(), anyString(), any());
            assertThat(sent).hasSize(6);
            assertThat(sent.get(5).text()).isEqualTo("普通聊天回复");
            String natural = "用历史数据试试512890跌破20日均线5%买入，看收益";
            when(router.classify(natural)).thenReturn(Kind.BACKTEST);
            var event = messageEvent("om_natural", CHAT, "p2p", OWNER, natural);
            listener.handleMessage(event);
            listener.handleMessage(event);
            verify(router).classify(natural);
            assertThat(studyService.store().findByMessageId("om_natural")).isPresent();
            assertThat(sent).hasSize(7);
            when(router.classify("刚才研究跑完没")).thenReturn(Kind.STATUS);
            listener.handleMessage(messageEvent("om_q", CHAT, "p2p", OWNER, "刚才研究跑完没"));
            assertThat(sent.getLast().text()).contains("最近研究进度");

            String secret = "请验一下我的持仓和账户余额";
            listener.handleMessage(messageEvent("om_private", CHAT, "p2p", OWNER, secret));
            verify(router, never()).classify(secret);
            assertThat(sent.getLast().text()).contains("未转发模型");

            when(router.classify(anyString())).thenReturn(Kind.BACKTEST);
            for (String input : List.of("不要回测512890，只讲原理", "试试这个策略", "查看1234567")) {
                listener.handleMessage(messageEvent("om_guard"+input.length(), CHAT, "p2p", OWNER, input));
                assertThat(studyService.store().findByMessageId("om_guard"+input.length())).isEmpty();
                assertThat(sent.getLast().text()).isEqualTo("普通聊天回复");
            }
            when(router.classify("帮我查证红利拥挤度")).thenReturn(Kind.EXPLORE);
            listener.handleMessage(messageEvent("om_explore", CHAT, "p2p", OWNER, "帮我查证红利拥挤度"));
            verify(aiReply).reply(anyString(), org.mockito.ArgumentMatchers.contains("查证公开资料"), any());
            when(router.classify("继续")).thenReturn(Kind.FOLLOWUP);
            listener.handleMessage(messageEvent("om_continue", CHAT, "p2p", OWNER, "继续"));
            verify(aiReply).reply(anyString(), org.mockito.ArgumentMatchers.contains("承接已有上下文"), any());
            when(router.classify(anyString())).thenReturn(Kind.CHAT);
            String question = "Gemini 通道为啥不可用啊？先排查一下它通道为啥不可用";
            listener.handleMessage(messageEvent("om_health", CHAT, "p2p", OWNER, question));
            assertThat(sent.getLast().text()).contains("分类通道正常", "本次未测试", "独立审核使用 quant_review");
            verify(aiReply, never()).reply(anyString(), org.mockito.ArgumentMatchers.eq(question), any());
            when(router.classify(anyString())).thenReturn(Kind.UNAVAILABLE);
            listener.handleMessage(messageEvent("om_health_error", CHAT, "p2p", OWNER, "Gemini 状态"));
            assertThat(sent.getLast().text()).contains("原因未确认").doesNotContain("分类通道正常");
            listener.handleMessage(messageEvent("om_fail", CHAT, "p2p", OWNER, natural));
            assertThat(sent.getLast().text()).contains("未新建任务");
            assertThat(studyService.store().findByMessageId("om_fail")).isEmpty();
            listener.stop();
        }
    }

    @Test
    void unboundCredentialsKeepDirectStudyOnNormalChatPath() throws Exception {
        Path dbFile = tempDir.resolve("unbound.db");
        List<SentMsg> sent = new ArrayList<>();
        FeishuSender sender = FeishuSender.withIdempotentDelivery((chatId, text, uuid) -> sent.add(new SentMsg(chatId, text, uuid)));
        AppCredentials unbound = new AppCredentials("cli_u", "sec_u");

        try (SqliteDatabase db = new SqliteDatabase(dbFile);
             AgentEventStore eventStore = new AgentEventStore(db, 7);
             StudyJobService studyService = new StudyJobService(
                     db, unbound, new FeishuAccessGuard(Set.of()), sender, eventStore,
                     (idea, jobId) -> new StudyReply("deepseek-v4.1-flash", "不应走异步研究"),
                     Clock.systemUTC(), "u-w", false, false,
                     3, 5, Duration.ofMinutes(2), Duration.ofSeconds(45),
                     Duration.ofSeconds(30), Duration.ofSeconds(30))) {

            AiReplyService aiReply = mock(AiReplyService.class);
            when(aiReply.newContext(anyString(), anyString())).thenAnswer(inv ->
                    eventStore.newContext("main:" + inv.getArgument(0), inv.getArgument(1)));
            when(aiReply.reply(anyString(), anyString(), any(RuntimeContext.class))).thenReturn("未绑定走普通聊天");

            GeminiIntent router = mock(GeminiIntent.class);
            when(router.classify(anyString())).thenReturn(Kind.CHAT);
            FeishuBotListener listener = new FeishuBotListener(
                    unbound, sender, aiReply, eventStore,
                    new FeishuMessageDedupStore(db, 7),
                    new FeishuAccessGuard(Set.of()),
                    null, null, studyService, router, false);

            listener.handleMessage(messageEvent("om_u_1", "oc_any", "p2p", "ou_any", "自主研究 512890 60日均线"));
            verify(aiReply).reply(anyString(), anyString(), any());
            assertThat(studyService.store().findByMessageId("om_u_1")).isEmpty();
            assertThat(sent).hasSize(1);
            assertThat(sent.getFirst().text()).isEqualTo("未绑定走普通聊天");
            listener.stop();
        }
    }

    private static P2MessageReceiveV1 messageEvent(String messageId, String chatId, String chatType,
                                                   String openId, String text) throws Exception {
        P2MessageReceiveV1 event = mock(P2MessageReceiveV1.class, RETURNS_DEEP_STUBS);
        EventMessage msg = mock(EventMessage.class);
        when(msg.getMessageId()).thenReturn(messageId);
        when(msg.getChatId()).thenReturn(chatId);
        when(msg.getChatType()).thenReturn(chatType);
        when(msg.getMessageType()).thenReturn("text");
        when(msg.getContent()).thenReturn("{\"text\":" + JSON.writeValueAsString(text) + "}");

        UserId userId = mock(UserId.class);
        when(userId.getOpenId()).thenReturn(openId);
        EventSender evSender = mock(EventSender.class);
        when(evSender.getSenderId()).thenReturn(userId);

        when(event.getEvent().getMessage()).thenReturn(msg);
        when(event.getEvent().getSender()).thenReturn(evSender);
        return event;
    }

    private record SentMsg(String chatId, String text, String uuid) {}
}
