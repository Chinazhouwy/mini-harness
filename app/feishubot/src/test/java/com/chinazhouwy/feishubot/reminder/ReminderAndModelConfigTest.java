package com.chinazhouwy.feishubot.reminder;

import com.chinazhouwy.feishubot.config.ModelConfig;
import com.chinazhouwy.feishubot.messaging.AppCredentials;
import com.chinazhouwy.feishubot.messaging.FeishuSender;
import com.chinazhouwy.feishubot.persistence.SqliteDatabase;
import com.chinazhouwy.feishubot.tool.DeepSeekWebTools;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证 P0-1 模型严格 OpenCode Go 校验与 P0-2 观察提醒、卡片回调和重启幂等恢复。 */
class ReminderAndModelConfigTest {

    @TempDir
    Path tempDir;

    @Test
    void modelConfigEnforcesOpenCodeGoWhenArenaEnvPresentAndNeverExposesKey() {
        Properties okProps = new Properties();
        okProps.setProperty("ARENA_LLM_PROVIDER", "opencode_go");
        okProps.setProperty("ARENA_LLM_API_BASE", "https://opencode.ai/zen/go/v1");
        okProps.setProperty("ARENA_LLM_MODEL", "deepseek-v4.1-flash-fast");
        okProps.setProperty("ARENA_LLM_API_KEY", "oc_sk_secret_value_123456");

        ModelConfig cfg = ModelConfig.fromProperties(okProps);
        assertThat(cfg.isOpenCodeGo()).isTrue();
        assertThat(cfg.provider()).isEqualTo("opencode_go");
        assertThat(cfg.model()).isEqualTo("deepseek-v4.1-flash-fast");
        assertThat(cfg.safeSummary())
                .contains("opencode_go")
                .contains("deepseek-v4.1-flash-fast")
                .doesNotContain("oc_sk_secret_value_123456");

        Properties badProps = new Properties();
        badProps.setProperty("ARENA_LLM_PROVIDER", "deepseek");
        badProps.setProperty("ARENA_LLM_API_BASE", "https://api.deepseek.com");
        badProps.setProperty("ARENA_LLM_MODEL", "deepseek-flash");
        badProps.setProperty("ARENA_LLM_API_KEY", "sk-123");
        assertThatThrownBy(() -> ModelConfig.fromProperties(badProps))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OpenCode Go configuration mismatch");
    }

    @Test
    void deepSeekWebToolsNeverReusesOpenCodeGoCredentials() {
        ModelConfig openCodeCfg = new ModelConfig("opencode_go", "oc_sk_opencode_secret_999",
                ModelConfig.OPENCODE_GO_BASE, ModelConfig.OPENCODE_GO_MODEL);
        // OpenCode Go 下无独立 DeepSeek Web Key 时必须彻底禁用，绝不把 oc_sk_* 传给 api.deepseek.com。
        DeepSeekWebTools disabled = new DeepSeekWebTools(
                new DeepSeekWebTools("", new StaticProvider<>(openCodeCfg)).isEnabled() ? "BAD" : "");
        assertThat(disabled.isEnabled()).isFalse();
        assertThat(new DeepSeekWebTools("", new StaticProvider<>(openCodeCfg)).isEnabled()).isFalse();
        // 即使显式误传 oc_sk_* 也必须拒绝。
        assertThat(new DeepSeekWebTools("oc_sk_wrong_provider_key").isEnabled()).isFalse();
        // 独立合法 DeepSeek key 可以启用。
        assertThat(new DeepSeekWebTools("sk-dedicated-deepseek-web-key").isEnabled()).isTrue();
    }

    @Test
    void midCloseActuallyComparesQuoteSnapshotsAndConditionFrameworkIsEdgeTriggered() {
        ZonedDateTime t1445 = ZonedDateTime.parse("2026-12-31T14:45:10+08:00");
        ZonedDateTime t1446 = ZonedDateTime.parse("2026-12-31T14:46:10+08:00");
        ZonedDateTime t1447 = ZonedDateTime.parse("2026-12-31T14:47:10+08:00");
        AppCredentials creds = new AppCredentials("cli_a", "sec_b", "ou_owner", "oc_bound_chat");
        List<String> sent = new ArrayList<>();
        FeishuSender sender = new FeishuSender((chatId, text) -> sent.add(text));
        AtomicReference<Double> nanruiPx = new AtomicReference<>(25.00);
        MarketObservationService.QuoteProvider quotes = () -> Map.of(
                "600406", new MarketObservationService.Quote("600406", "国电南瑞", t1446, nanruiPx.get(), 0.40),
                "512890", new MarketObservationService.Quote("512890", "红利低波", t1446, 1.180, -0.10)
        );
        Clock fixedClock = Clock.fixed(Instant.from(t1446), ChinaTradingCalendar.SHANGHAI);

        try (SqliteDatabase db = new SqliteDatabase(tempDir.resolve("diff.db"))) {
            ReminderStateStore store = new ReminderStateStore(db);
            MarketObservationService svc = new MarketObservationService(creds, sender, store, true, fixedClock, quotes);
            assertThat(svc.tick(t1445)).isTrue(); // 记录 25.00 快照
            nanruiPx.set(25.25);                  // 上涨 +1.00%
            assertThat(svc.tick(t1446)).isTrue();
            assertThat(sent.get(1)).contains("+1.00%").doesNotContain("状态未变，仅观察行情");
            // 价格未变时明确说明“较上次无变化（未执行策略判断）”
            assertThat(svc.tick(t1447)).isTrue();
            assertThat(sent.get(2)).contains("较上次无变化").contains("未执行策略判断");

            // 验证成交金额/剩余数量反馈解析与普通研究问题放行（部分成交与待确认严格区分）
            var partial = ReminderControlPolicy.parseFeedback("部分成交5000元,剩余3000元");
            assertThat(partial.mode()).isEqualTo("partial");
            assertThat(partial.formatDetail()).contains("累计=5000元，剩余=3000元");
            var pending = ReminderControlPolicy.parseFeedback("已下单待确认5000元");
            assertThat(pending.mode()).isEqualTo("pending");
            assertThat(ReminderControlPolicy.isDirectControlReply("帮我分析纳指513100溢价率策略")).isFalse();

            // 验证未启用条件提醒与夜间风控默认不触发，启用后边沿触发且持续满足不重复催促
            ReminderConditionEngine disabledEngine = new ReminderConditionEngine(store, false, false, Map.of("NDX", 3.0));
            assertThat(disabledEngine.evaluateConditions(true, false, Set.of("BUY_512890"))).isEmpty();
            assertThat(disabledEngine.evaluateNightRisks(true, Map.of("k", "市场剧烈波动"), Map.of("NDX", -4.5))).isEmpty();

            ReminderConditionEngine activeEngine = new ReminderConditionEngine(store, true, true, Map.of("NDX", 3.0, "GOLD", 2.5));
            assertThat(activeEngine.evaluateConditions(true, false, Set.of("BUY_512890"))).containsExactly("BUY_512890");
            assertThat(activeEngine.evaluateConditions(true, false, Set.of("BUY_512890"))).isEmpty(); // 持续满足不重复
            assertThat(activeEngine.evaluateConditions(true, false, Set.of())).isEmpty();              // 解除
            assertThat(activeEngine.evaluateConditions(true, false, Set.of("BUY_512890"))).containsExactly("BUY_512890"); // 再次触发
            assertThat(activeEngine.evaluateNightRisks(true, Map.of(), Map.of("NDX", -3.8, "GOLD", 1.0)))
                    .containsExactly("风险/市场剧烈波动/NDX");
            assertThat(activeEngine.evaluateNightRisks(true, Map.of(), Map.of("NDX", -4.1, "GOLD", 1.0))).isEmpty();
        }
    }

    @Test
    void failedSendOrStaleQuoteNeverOverwritesBaselineAndPerItemFeedbackIsIsolated() {
        ZonedDateTime t1445 = ZonedDateTime.parse("2026-12-31T14:45:10+08:00");
        ZonedDateTime t1446 = ZonedDateTime.parse("2026-12-31T14:46:10+08:00");
        ZonedDateTime t1447 = ZonedDateTime.parse("2026-12-31T14:47:10+08:00");
        AppCredentials creds = new AppCredentials("cli_a", "sec_b", "ou_owner", "oc_bound_chat");
        AtomicReference<Boolean> shouldFailSend = new AtomicReference<>(false);
        List<String> sent = new ArrayList<>();
        FeishuSender sender = new FeishuSender((chatId, text) -> {
            if (shouldFailSend.get()) {
                throw new RuntimeException("simulated network timeout");
            }
            sent.add(text);
        });
        AtomicReference<Double> px = new AtomicReference<>(25.00);
        AtomicReference<ZonedDateTime> quoteTs = new AtomicReference<>(t1445);
        MarketObservationService.QuoteProvider quotes = () -> Map.of(
                "600406", new MarketObservationService.Quote("600406", "国电南瑞", quoteTs.get(), px.get(), 0.40),
                "512890", new MarketObservationService.Quote("512890", "红利低波", quoteTs.get(), 1.180, -0.10)
        );
        Clock fixedClock = Clock.fixed(Instant.from(t1446), ChinaTradingCalendar.SHANGHAI);

        try (SqliteDatabase db = new SqliteDatabase(tempDir.resolve("baseline.db"))) {
            ReminderStateStore store = new ReminderStateStore(db);
            MarketObservationService svc = new MarketObservationService(creds, sender, store, true, fixedClock, quotes);
            // 14:45 成功发送，基线为 25.00
            assertThat(svc.tick(t1445)).isTrue();
            // 14:46 价格涨至 25.50（+2%），但发送失败 -> 基线必须仍保持 25.00，不得被覆盖！
            px.set(25.50);
            quoteTs.set(t1446);
            shouldFailSend.set(true);
            assertThat(svc.tick(t1446)).isFalse();
            // 14:47 恢复发送，仍为 25.50 -> 相对上次成功通知(25.00)仍应准确报告 +2.00% 变化！
            shouldFailSend.set(false);
            quoteTs.set(t1447);
            assertThat(svc.tick(t1447)).isTrue();
            assertThat(sent.getLast()).contains("+2.00%");

            // 分标的反馈隔离：512890 部分成交（仍有余量）保持提醒，全部成交后仅停催 512890 而不影响 600406，且 LogSanitizer 脱敏 oc_sk_* 密钥
            String itemReply = svc.handleTextControl("m_item_1", "oc_bound_chat", "512890部分成交5000元均价1.182剩余3000元");
            assertThat(itemReply).contains("512890").contains("其他独立标的提醒不受影响");
            assertThat(svc.isItemSuppressed("oc_bound_chat", LocalDate.of(2026, 12, 31), "512890")).isFalse();
            svc.handleTextControl("m_item_2", "oc_bound_chat", "512890已成交");
            assertThat(svc.isItemSuppressed("oc_bound_chat", LocalDate.of(2026, 12, 31), "512890")).isTrue();
            assertThat(svc.isItemSuppressed("oc_bound_chat", LocalDate.of(2026, 12, 31), "600406")).isFalse();
            assertThat(com.chinazhouwy.feishubot.monitor.LogSanitizer.redactSecrets("key=oc_sk_abcdef1234567890"))
                    .doesNotContain("abcdef1234567890");
        }
    }

    private record StaticProvider<T>(T value) implements org.springframework.beans.factory.ObjectProvider<T> {
        @Override public T getObject(Object... args) { return value; }
        @Override public T getIfAvailable() { return value; }
        @Override public T getIfUnique() { return value; }
        @Override public T getObject() { return value; }
    }

    @Test
    void tradingCalendarMatchesPreopenHalfHourCloseWindowAndRejectsHolidaysAndAfter1500() {
        assertThat(ChinaTradingCalendar.isTradingDay(LocalDate.of(2026, 12, 31))).isTrue();
        assertThat(ChinaTradingCalendar.isTradingDay(LocalDate.of(2026, 1, 1))).isFalse();
        assertThat(ChinaTradingCalendar.isTradingDay(LocalDate.of(2026, 12, 26))).isFalse(); // Saturday

        assertThat(ChinaTradingCalendar.scheduledSlot(ZonedDateTime.parse("2026-12-31T09:00:10+08:00"))).isEqualTo("09:00");
        assertThat(ChinaTradingCalendar.scheduledSlot(ZonedDateTime.parse("2026-12-31T10:30:05+08:00"))).isEqualTo("10:30");
        assertThat(ChinaTradingCalendar.scheduledSlot(ZonedDateTime.parse("2026-12-31T14:45:02+08:00"))).isEqualTo("14:45");
        assertThat(ChinaTradingCalendar.scheduledSlot(ZonedDateTime.parse("2026-12-31T14:59:10+08:00"))).isEqualTo("14:59");
        assertThat(ChinaTradingCalendar.scheduledSlot(ZonedDateTime.parse("2026-12-31T15:00:00+08:00"))).isNull();
        assertThat(ChinaTradingCalendar.scheduledSlot(ZonedDateTime.parse("2026-01-01T09:00:10+08:00"))).isNull();
    }

    @Test
    void observationReminderLifecycleSupportsIdempotencyCardFeedbackAndRestartRecovery() {
        Path dbFile = tempDir.resolve("reminders.db");
        ZonedDateTime t0900 = ZonedDateTime.parse("2026-12-31T09:00:10+08:00");
        ZonedDateTime t1000 = ZonedDateTime.parse("2026-12-31T10:00:10+08:00");
        ZonedDateTime t1030 = ZonedDateTime.parse("2026-12-31T10:30:10+08:00");
        ZonedDateTime t1446 = ZonedDateTime.parse("2026-12-31T14:46:10+08:00");

        AppCredentials creds = new AppCredentials("cli_a", "sec_b", "ou_owner", "oc_bound_chat");
        List<String> sent = new ArrayList<>();
        FeishuSender sender = new FeishuSender((chatId, text) -> sent.add(chatId + "|" + text));
        MarketObservationService.QuoteProvider fakeQuotes = () -> Map.of(
                "600406", new MarketObservationService.Quote("600406", "国电南瑞", t0900, 25.10, 0.40),
                "512890", new MarketObservationService.Quote("512890", "红利低波", t0900, 1.182, -0.17)
        );
        Clock fixedClock = Clock.fixed(Instant.from(t0900), ChinaTradingCalendar.SHANGHAI);

        String cardMsgId;
        try (SqliteDatabase db = new SqliteDatabase(dbFile)) {
            ReminderStateStore store = new ReminderStateStore(db);
            MarketObservationService svc = new MarketObservationService(creds, sender, store, true, fixedClock, fakeQuotes);

            // 09:00 发送观察卡片，且同分钟重复 tick 幂等跳过。
            assertThat(svc.tick(t0900)).isTrue();
            assertThat(svc.tick(t0900)).isFalse();
            assertThat(sent).hasSize(1);
            assertThat(sent.getFirst()).contains("行情观察 · 未启用买卖策略").contains("暂停提醒");

            // 模拟卡片点击「暂停提醒」：先验证未授权用户与伪造卡片会被拒绝。
            var deniedUser = svc.handleCardAction("ou_stranger", "oc_bound_chat", "any", "ev1",
                    Map.of("control", "暂停提醒", "day", "2026-12-31"), Map.of());
            assertThat(deniedUser.toastType()).isEqualTo("error");

            var fakeCard = svc.handleCardAction("ou_owner", "oc_bound_chat", "om_unknown", "ev2",
                    Map.of("control", "暂停提醒", "day", "2026-12-31"), Map.of());
            assertThat(fakeCard.toastType()).isEqualTo("error");

            // 取出登记的真实 message_id，执行合法暂停回调。
            cardMsgId = db.read(conn -> {
                try (var rs = conn.createStatement().executeQuery("SELECT message_id FROM reminder_deliveries LIMIT 1")) {
                    return rs.next() ? rs.getString(1) : "";
                }
            });
            assertThat(sent.getFirst()).contains("暂停红利低波").contains("暂停国电南瑞");
            svc.handleCardAction("ou_owner", "oc_bound_chat", cardMsgId, "ev-item",
                    Map.of("scope", "512890", "control", "暂停提醒", "day", "2026-12-31"), Map.of());
            assertThat(svc.isItemSuppressed("oc_bound_chat", t0900.toLocalDate(), "512890")).isTrue();
            assertThat(svc.isItemSuppressed("oc_bound_chat", t0900.toLocalDate(), "600406")).isFalse();
            svc.handleCardAction("ou_owner", "oc_bound_chat", cardMsgId, "ev-resume",
                    Map.of("scope", "512890", "control", "继续提醒", "day", "2026-12-31"), Map.of());
            var paused = svc.handleCardAction("ou_owner", "oc_bound_chat", cardMsgId, "ev3",
                    Map.of("control", "暂停提醒", "day", "2026-12-31"), Map.of());
            assertThat(paused.toastType()).isEqualTo("info");
            assertThat(paused.toastContent()).contains("已暂停");
            // 同一 eventId 重复回调幂等。
            var dup = svc.handleCardAction("ou_owner", "oc_bound_chat", cardMsgId, "ev3",
                    Map.of("control", "暂停提醒", "day", "2026-12-31"), Map.of());
            assertThat(dup.toastContent()).contains("已处理过");
        }

        // 模拟服务重启：重新打开 SQLite，确认暂停状态和已发送记录均完整恢复。
        try (SqliteDatabase db2 = new SqliteDatabase(dbFile)) {
            ReminderStateStore store2 = new ReminderStateStore(db2);
            MarketObservationService svc2 = new MarketObservationService(creds, sender, store2, true, fixedClock, fakeQuotes);

            // 暂停态下 10:00 不应推送。
            assertThat(svc2.tick(t1000)).isFalse();
            assertThat(sent).hasSize(1);

            // 文字回复「继续提醒」后恢复推送，10:30 与 14:46 正常触发。
            String resumed = svc2.handleTextControl("m_resume", "oc_bound_chat", "继续提醒");
            assertThat(resumed).contains("已恢复");
            assertThat(svc2.tick(t1030)).isTrue();
            assertThat(svc2.tick(t1446)).isTrue();
            assertThat(sent).hasSize(3);

            // 反馈「已成交」后停止当日重复提醒。
            String done = svc2.handleTextControl("m_done", "oc_bound_chat", "已成交");
            assertThat(done).contains("停止该事项今日重复提醒");
            assertThat(svc2.tick(ZonedDateTime.parse("2026-12-31T14:47:10+08:00"))).isFalse();
        }
    }

    @Test
    void round3PerItemSuppressionAndPartialFillRemainingCalculationWorkEndToEnd() throws Exception {
        Path dbFile = tempDir.resolve("per-item.db");
        List<String> sent = new ArrayList<>();
        AppCredentials creds = new AppCredentials("cli_test", "sec", "ou_owner", "oc_bound_chat");
        FeishuSender sender = new FeishuSender((chatId, text) -> sent.add(chatId + "|" + text));
        ZonedDateTime base = ZonedDateTime.parse("2026-12-31T14:45:10+08:00");
        Clock fixedClock = Clock.fixed(base.toInstant(), ChinaTradingCalendar.SHANGHAI);
        MarketObservationService.QuoteProvider quotes = () -> Map.of(
                "600406", new MarketObservationService.Quote("600406", "国电南瑞", base, 25.00, 0.50),
                "512890", new MarketObservationService.Quote("512890", "红利低波", base, 1.150, 0.20)
        );
        try (SqliteDatabase db = new SqliteDatabase(dbFile)) {
            ReminderStateStore store = new ReminderStateStore(db);
            MarketObservationService svc = new MarketObservationService(creds, sender, store, true, fixedClock, quotes);

            // 部分成交：计划 5000 元，首次成交 2000 元 -> 剩余 3000 元，仍保持提醒！
            String p1 = svc.handleTextControl("p1", "oc_bound_chat", "512890 部分成交 2000元 计划5000元");
            assertThat(svc.handleTextControl("p1", "oc_bound_chat", "512890 部分成交 2000元 计划5000元"))
                    .contains("已处理过");
            assertThat(p1).contains("剩余=3000元").contains("保持后续提醒");
            assertThat(svc.isItemSuppressed("oc_bound_chat", base.toLocalDate(), "512890")).isFalse();
            assertThat(svc.tick(base)).isTrue();
            assertThat(sent.getLast()).contains("红利低波").contains("部分成交余3000元").contains("国电南瑞");

            // 二次部分成交 3000 元 -> 余量归零自动转为 done，仅停催 512890，600406 继续发送！
            String p2 = svc.handleTextControl("p2", "oc_bound_chat", "512890 部分成交 3000元");
            assertThat(p2).contains("停止该事项今日重复提醒");
            assertThat(svc.isItemSuppressed("oc_bound_chat", base.toLocalDate(), "512890")).isTrue();
            assertThat(svc.isItemSuppressed("oc_bound_chat", base.toLocalDate(), "600406")).isFalse();

            // 14:46 tick：只报国电南瑞，不再催促红利低波
            assertThat(svc.tick(ZonedDateTime.parse("2026-12-31T14:46:10+08:00"))).isTrue();
            assertThat(sent.getLast()).contains("国电南瑞").doesNotContain("红利低波 1.150");

            // 条件提醒过滤同样按标的隔离
            var unsuppressed = svc.filterUnsuppressedConditions("oc_bound_chat", base.toLocalDate(),
                    Map.of("512890", "cond:512890", "600406", "cond:600406"));
            assertThat(unsuppressed).containsExactly("cond:600406");

            // 600406 也标记已下单待确认（区别于已成交且禁止重复催促）后，两个核心事项均停催 -> 14:47 不再发送！
            String pending = svc.handleTextControl("p3", "oc_bound_chat", "600406 已下单待确认");
            assertThat(pending).contains("禁止重复下单提示");
            assertThat(svc.tick(ZonedDateTime.parse("2026-12-31T14:47:10+08:00"))).isFalse();
            assertThat(sent).hasSize(2);
        }
    }
}
