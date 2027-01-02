package com.chinazhouwy.feishubot.messaging;

import com.chinazhouwy.feishubot.bot.AgentFactory;
import com.chinazhouwy.feishubot.bot.AgentWorkspace;
import com.chinazhouwy.feishubot.bot.AiReplyService;
import com.chinazhouwy.feishubot.bot.BotRegistry;
import com.chinazhouwy.feishubot.bot.SessionTurnCoordinator;
import com.chinazhouwy.feishubot.monitor.AgentEventStore;
import com.chinazhouwy.feishubot.monitor.LogSanitizer;
import com.chinazhouwy.feishubot.persistence.SqliteAgentStateStore;
import com.chinazhouwy.feishubot.persistence.SqliteDatabase;
import com.chinazhouwy.feishubot.schedule.BotTaskScheduler;
import com.chinazhouwy.feishubot.schedule.ScheduleTaskTool;
import com.chinazhouwy.feishubot.tool.DeepSeekWebTools;
import com.chinazhouwy.feishubot.tool.FeishuTools;
import com.chinazhouwy.feishubot.tool.QuantResearchTool;
import com.lark.oapi.service.im.v1.model.EventMessage;
import com.lark.oapi.service.im.v1.model.EventSender;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1Data;
import com.lark.oapi.service.im.v1.model.UserId;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import reactor.core.publisher.Flux;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import com.lark.oapi.service.im.v1.resource.MessageReaction;
import com.lark.oapi.service.im.v1.model.CreateMessageReactionResp;
import com.lark.oapi.service.im.v1.model.CreateMessageReactionRespBody;
import com.lark.oapi.service.im.v1.model.DeleteMessageReactionResp;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 飞书消息去重、白名单守卫、日志脱敏与量化只读 Tool（含 Java 21 Unix Domain Socket）测试。 */
class FeishuGatewayAndQuantTest {

    @TempDir
    Path tempDir;

    @Test
    void genericStudyRoutingDoesNotRequireSpecificInstrument() {
        assertThat(FeishuBotListener.isStudyRequest("你试试这个策略？双因子回测方案 513100")).isTrue();
        assertThat(FeishuBotListener.isStudyRequest("自主研究 510300 上穿均线后买入")).isTrue();
        assertThat(FeishuBotListener.isStudyRequest("自定义回测 518880，比较两组窗口")).isTrue();
        assertThat(FeishuBotListener.isStudyRequest("513100 今天怎么样")).isFalse();
        assertThat(FeishuBotListener.isStudyRequest("继续提醒")).isFalse();
    }

    @Test
    void dedupStoreClaimsExactlyOnceUnderVirtualThreadRace() throws Exception {
        try (SqliteDatabase db = new SqliteDatabase(tempDir.resolve("dedup.db"));
             var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            FeishuMessageDedupStore dedup = new FeishuMessageDedupStore(db, 7);
            AtomicInteger winners = new AtomicInteger();
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                futures.add(exec.submit(() -> {
                    if (dedup.tryClaim("om_dup_001", "oc_chat_1")) {
                        winners.incrementAndGet();
                    }
                }));
            }
            for (Future<?> f : futures) f.get(10, TimeUnit.SECONDS);
            assertThat(winners.get()).isEqualTo(1);
            assertThat(dedup.tryClaim("om_dup_001", "oc_chat_1")).isFalse();
            assertThat(dedup.pruneBefore(System.currentTimeMillis() + 10_000)).isEqualTo(1);
            assertThat(dedup.tryClaim("om_dup_001", "oc_chat_1")).isTrue();
        }
    }

    @Test
    void accessGuardEnforcesAllowlistAndAllowsAllWhenUnconfigured() {
        FeishuAccessGuard open = new FeishuAccessGuard(Set.of());
        assertThat(open.isRestricted()).isFalse();
        assertThat(open.isAllowed("ou_anyone")).isTrue();

        FeishuAccessGuard strict = new FeishuAccessGuard("ou_owner_1, ou_owner_2");
        assertThat(strict.isRestricted()).isTrue();
        assertThat(strict.isAllowed("ou_owner_1")).isTrue();
        assertThat(strict.isAllowed("ou_stranger")).isFalse();
        assertThat(strict.isAllowed(null)).isFalse();
    }

    @Test
    void logSanitizerMasksSecretsAndIds() {
        assertThat(LogSanitizer.maskId("ou_1234567890ab")).isEqualTo("ou_123***ab");
        String redacted = LogSanitizer.redactSecrets("Authorization: Bearer tok_abcdef123456 cli_a1b2c3d4e5");
        assertThat(redacted).doesNotContain("tok_abcdef123456").doesNotContain("a1b2c3d4e5");
        assertThat(LogSanitizer.preview("line1\nline2", 20)).isEqualTo("line1\\nline2");
    }

    @Test
    void quantToolEnforcesGuardrailsAndTalksOverUnixDomainSocket() throws Exception {
        // 1. 参数超长与不支持策略均不伪造成功。
        QuantResearchTool unsupportedTool = new QuantResearchTool((id, idea) ->
                new QuantResearchTool.BacktestOutcome.Unsupported("不支持杠杆与个股择股"));
        ToolResultBlock tooLong = unsupportedTool.backtest("a".repeat(401));
        assertThat(tooLong.getState()).isEqualTo(ToolResultState.ERROR);
        ToolResultBlock rejected = unsupportedTool.backtest("两倍杠杆买茅台");
        assertThat(rejected.getState()).isEqualTo(ToolResultState.ERROR);
        assertThat(rejected.getOutput().toString()).contains("暂不支持");

        // 2. 真实本机 Java 21 Unix Domain Socket 端到端回测通信测试。
        Path sock = tempDir.resolve("quant-idea.sock");
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(sock));
            Thread serverThread = Thread.ofVirtual().start(() -> {
                try (SocketChannel client = server.accept()) {
                    ByteBuffer in = ByteBuffer.allocate(2048);
                    client.read(in);
                    String reply = """
                            {"id":"abc123","title":"红利低波 512890 · 60 日均线网格 · 底仓 80%","start":"2021-12-27","end":"2026-12-25",
                             "capital":10000,"logic":"按均线高低位分批调仓。","rule":{"symbol":"512890","kind":"grid"},
                             "strategy":{"final":14625.38,"gain":46.25,"drawdown":-13.55,"trades":181,"costs":940.81},
                             "hold":{"final":15665.02,"gain":56.65,"drawdown":-14.12,"trades":1,"costs":9.98}}
                            """;
                    client.write(ByteBuffer.wrap(reply.getBytes(StandardCharsets.UTF_8)));
                } catch (Exception ignored) {
                }
            });

            QuantResearchTool udsTool = new QuantResearchTool(sock.toString(), "", "");
            ToolResultBlock ok = udsTool.backtest("红利低波512890 60日均线网格近5年1万元");
            serverThread.join(3_000);
            assertThat(ok.getState()).isEqualTo(ToolResultState.SUCCESS);
            String text = ok.getOutput().toString();
            assertThat(text).contains("512890").contains("+46.25%").contains("14625.38 元")
                    .contains("-13.55%").contains("940.81 元").contains("+56.65%").contains("15665.02 元");
        }
    }

    @Test
    void appCredentialsVerifiesSystemdBoundJsonHashAndRejectsTampering() throws Exception {
        String app = "cli_demo_app";
        String secret = "sec_demo";
        String chat = "oc_demo_chat";
        String owner = "ou_demo_owner";
        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest((app + "|" + chat + "|" + owner).getBytes(StandardCharsets.UTF_8));
        String bound = HexFormat.of().formatHex(hash);
        Path validFile = tempDir.resolve("quant-feishu");
        Files.writeString(validFile, "{\"app\":\"" + app + "\",\"secret\":\"" + secret
                + "\",\"chat\":\"" + chat + "\",\"owner\":\"" + owner + "\",\"bound\":\"" + bound + "\"}");

        AppCredentials creds = AppCredentials.loadFromBoundJson(validFile);
        assertThat(creds.appId()).isEqualTo(app);
        assertThat(creds.ownerOpenId()).isEqualTo(owner);
        assertThat(creds.boundChatId()).isEqualTo(chat);

        Path tampered = tempDir.resolve("quant-feishu-bad");
        Files.writeString(tampered, "{\"app\":\"" + app + "\",\"secret\":\"" + secret
                + "\",\"chat\":\"" + chat + "\",\"owner\":\"ou_attacker\",\"bound\":\"" + bound + "\"}");
        assertThatThrownBy(() -> AppCredentials.loadFromBoundJson(tampered))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("bound SHA-256");
    }

    @Test
    void feishuSenderBuildsCardV2JsonAndNormalizesMarkdown() {
        String cardJson = FeishuSender.buildCardJson("【小飞】**1. 可用策略 **\n\n| 策略 | 说明 |\n|---|---|\n| `grid` | 网格 |");
        assertThat(cardJson).contains("\"schema\":\"2.0\"")
                .contains("\"tag\":\"markdown\"")
                .contains("**1. 可用策略**")
                .doesNotContain("【小飞】")
                .contains("| `grid` | 网格 |");
    }

    @Test
    void quantStrategiesToolFormatsArenaPlansAndIdeas() {
        String sample = """
                {"plans":[{"id":"grid-v1","timer":true,"running":false,"next":"Thu 2026-12-31 21:05:32 CST",
                  "status":{"state":"stale","as_of":"2026-12-25"},
                  "plan":{"plan":{"symbol":"sh512890","strategy":"grid"}},
                  "history":{"start":"2019-04-22","end":"2026-12-25","results":{"10000":{"final":18437.16,"drawdown_pct":-14.87,"trades":286}}}}],
                 "ideas":[{"id":"111111111111111111111111","title":"红利低波 512890 · 网格","start":"2021-12-27","end":"2026-12-25",
                  "strategy":{"gain":46.25,"final":14625.38,"drawdown":-13.55},"hold":{"gain":56.65,"final":15665.02}}]}
                """;
        QuantResearchTool tool = new QuantResearchTool((id, idea) -> new QuantResearchTool.BacktestOutcome.Failed("unused"), () -> sample);
        ToolResultBlock res = tool.listStrategies();
        assertThat(res.getState()).isEqualTo(ToolResultState.SUCCESS);
        assertThat(res.getOutput().toString())
                .contains("grid-v1").contains("sh512890").contains("18437.16").contains("+46.25%");
    }

    @Test
    void quantBacktestUsesDistinctRunIdPerMessageToPreventStaleCacheReuse() {
        CopyOnWriteArrayList<String> ids = new CopyOnWriteArrayList<>();
        QuantResearchTool tool = new QuantResearchTool((id, idea) -> {
            ids.add(id);
            return new QuantResearchTool.BacktestOutcome.Success(id, "512890", "grid", "2021~2026", "+40%", "-10%", "10元", "+35%", "ok");
        });
        io.agentscope.core.agent.RuntimeContext ctx1 = io.agentscope.core.agent.RuntimeContext.builder().sessionId("s1").build();
        ctx1.put(com.chinazhouwy.feishubot.bot.ChatTarget.class, new com.chinazhouwy.feishubot.bot.ChatTarget("main", "oc_1", "om_msg_1"));
        io.agentscope.core.agent.RuntimeContext ctx2 = io.agentscope.core.agent.RuntimeContext.builder().sessionId("s1").build();
        ctx2.put(com.chinazhouwy.feishubot.bot.ChatTarget.class, new com.chinazhouwy.feishubot.bot.ChatTarget("main", "oc_1", "om_msg_2"));

        tool.backtest(ctx1, "回测红利低波512890近五年网格");
        tool.backtest(ctx1, "回测红利低波512890近五年网格"); // 同消息重投 -> 幂等 ID
        tool.backtest(ctx2, "回测红利低波512890近五年网格"); // 新消息重跑 -> 必须不同 runId
        assertThat(ids).hasSize(3);
        assertThat(ids.get(0)).isEqualTo(ids.get(1));
        assertThat(ids.get(2)).isNotEqualTo(ids.get(0));
    }

    @Test
    void feishuCodecExtractsPostRichTextBothFlatAndLocalized() {
        String flatPost = "{\"title\":\"\",\"content\":[[{\"tag\":\"text\",\"text\":\"目前有哪些策略在运行\"}]]}";
        assertThat(FeishuMessageCodec.extractMessageText("post", flatPost)).isEqualTo("目前有哪些策略在运行");

        String localizedPost = "{\"zh_cn\":{\"title\":\"回测请求\",\"content\":[[{\"tag\":\"text\",\"text\":\"帮我测 512890\"}],[{\"tag\":\"a\",\"text\":\"说明\",\"href\":\"https://example.com\"}]]}}";
        assertThat(FeishuMessageCodec.extractMessageText("post", localizedPost))
                .contains("回测请求").contains("帮我测 512890").contains("https://example.com");
    }

    @Test
    void listenerBlocksUnauthorizedSenderAndDeduplicatesMessageOffline() throws Exception {
        AtomicInteger modelCalls = new AtomicInteger();
        Model stub = new Model() {
            @Override
            public Flux<ChatResponse> stream(List<io.agentscope.core.message.Msg> m, List<ToolSchema> t, GenerateOptions o) {
                if (modelCalls.incrementAndGet() > 1) {
                    return Flux.error(new IllegalStateException("timeout", new java.util.concurrent.TimeoutException()));
                }
                return Flux.just(ChatResponse.builder().content(List.of(TextBlock.builder().text("pong").build())).build());
            }
            @Override
            public String getModelName() { return "stub"; }
        };
        CopyOnWriteArrayList<String> delivered = new CopyOnWriteArrayList<>();
        try (SqliteDatabase db = new SqliteDatabase(tempDir.resolve("listener.db"));
             AgentEventStore eventStore = new AgentEventStore(db, 14);
             BotTaskScheduler scheduler = new BotTaskScheduler(db, null);
             SessionTurnCoordinator coordinator = new SessionTurnCoordinator(4, Duration.ofSeconds(5))) {
            SqliteAgentStateStore stateStore = new SqliteAgentStateStore(db, (Path) null);
            AgentWorkspace workspace = new AgentWorkspace(tempDir.resolve("l-ws"));
            AgentFactory factory = new AgentFactory(stub, stateStore, new FeishuTools(tempDir.resolve("l-home")),
                    new DeepSeekWebTools(""), new ScheduleTaskTool(scheduler), null, eventStore, workspace);
            MessageReaction reactions = mock(MessageReaction.class);
            var created = mock(CreateMessageReactionResp.class);
            var body = mock(CreateMessageReactionRespBody.class);
            when(body.getReactionId()).thenReturn("reaction");
            when(created.getData()).thenReturn(body);
            when(created.success()).thenReturn(true);
            when(reactions.create(any())).thenReturn(created);
            var deleted = mock(DeleteMessageReactionResp.class);
            when(deleted.success()).thenReturn(true);
            when(reactions.delete(any())).thenReturn(deleted);
            FeishuSender sender = new FeishuSender((c, txt) -> delivered.add(c + ":" + txt), reactions);
            AiReplyService replyService = new AiReplyService(factory, new BotRegistry(), eventStore,
                    scheduler, sender, null, coordinator);
            FeishuMessageDedupStore dedup = new FeishuMessageDedupStore(db, 7);
            FeishuAccessGuard guard = new FeishuAccessGuard(Set.of("ou_owner"));
            FeishuBotListener listener = new FeishuBotListener(
                    new AppCredentials("cli_test_id", "test_secret", "ou_owner", "oc_1"),
                    sender, replyService, eventStore, dedup, guard, false);
            try {
                listener.handleMessage(buildEvent("om_ledger_denied", "oc_1", "ou_stranger", "最新持仓"));
                listener.handleMessage(buildEvent("om_ledger_group", "oc_2", "ou_owner", "最新持仓"));
                listener.handleMessage(buildEvent("om_wrong_chat", "oc_2", "ou_owner", "hi"));
                var group = buildEvent("om_group", "oc_1", "ou_owner", "hi");
                group.getEvent().getMessage().setChatType("group");
                listener.handleMessage(group);
                listener.handleMessage(buildEvent("om_1", "oc_1", "ou_stranger", "hi"));
                assertThat(modelCalls.get()).isZero();
                assertThat(delivered).isEmpty();

                listener.handleMessage(buildEvent("om_2", "oc_1", "ou_owner", "hi"));
                listener.handleMessage(buildEvent("om_2", "oc_1", "ou_owner", "hi")); // duplicate redelivery
                assertThat(modelCalls.get()).isEqualTo(1);
                assertThat(delivered).hasSize(1);
                listener.handleMessage(buildEvent("om_ledger", "oc_1", "ou_owner", "持仓帮助"));
                assertThat(delivered.get(1)).contains("记成交");
                assertThat(modelCalls.get()).isEqualTo(1);
                verify(reactions).create(argThat(r -> r.getMessageId().equals("om_2")
                        && "Typing".equals(r.getCreateMessageReactionReqBody().getReactionType().getEmojiType())));
                verify(reactions).delete(argThat(r -> r.getMessageId().equals("om_2") && r.getReactionId().equals("reaction")));
                listener.handleMessage(buildEvent("om_timeout", "oc_1", "ou_owner", "继续"));
                assertThat(delivered.get(2)).contains("超时", "已停止");
                verify(reactions).delete(argThat(r -> r.getMessageId().equals("om_timeout")));
                verify(reactions,times(2)).create(any());
            } finally {
                listener.stop();
                replyService.close();
                factory.close();
            }
        }
    }

    private static P2MessageReceiveV1 buildEvent(String msgId, String chatId, String openId, String text) {
        UserId uid = new UserId();
        uid.setOpenId(openId);
        EventSender sender = new EventSender();
        sender.setSenderId(uid);
        EventMessage msg = new EventMessage();
        msg.setMessageId(msgId);
        msg.setChatId(chatId);
        msg.setChatType("p2p");
        msg.setMessageType("text");
        msg.setContent("{\"text\":\"" + text + "\"}");
        P2MessageReceiveV1Data data = new P2MessageReceiveV1Data();
        data.setSender(sender);
        data.setMessage(msg);
        P2MessageReceiveV1 event = new P2MessageReceiveV1();
        event.setEvent(data);
        return event;
    }

    @Test void modelLabelComesBeforeDividerAndAnswer() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var body = FeishuSender.buildCardJson("模型 · OpenCode Go · MiniMax M4\n──────────\n正文");
        var parts = json.readTree(body).path("body").path("elements");
        assertThat(parts.size()).isEqualTo(3);
        assertThat(parts.get(0).path("content").asText()).contains("OpenCode Go · MiniMax M4");
        assertThat(parts.get(1).path("tag").asText()).isEqualTo("hr");
        assertThat(parts.get(2).path("content").asText()).isEqualTo("正文");
        assertThat(FeishuSender.buildCardJson("继续等")).doesNotContain("模型 ·");
    }
}
