package com.chinazhouwy.feishubot.reminder;

import com.chinazhouwy.feishubot.messaging.AppCredentials;
import com.chinazhouwy.feishubot.messaging.FeishuSender;
import com.chinazhouwy.feishubot.monitor.LogSanitizer;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 确定性交易日行情观察提醒服务（零模型调用、未获准买卖策略前仅展示观察行情与真实前后变化、不生成虚假买卖建议）。
 */
@Component
public final class MarketObservationService {
    private static final Logger log = LoggerFactory.getLogger(MarketObservationService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Charset GBK = Charset.forName("GBK");
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final DateTimeFormatter DAY_CN = DateTimeFormatter.ofPattern("yyyy年MM月dd日");
    private static final DateTimeFormatter SHORT_TS = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private static final Map<String, String> OBSERVED_SYMBOLS = new LinkedHashMap<>();
    static {
        OBSERVED_SYMBOLS.put("600406", "国电南瑞");
        OBSERVED_SYMBOLS.put("512890", "红利低波");
        OBSERVED_SYMBOLS.put("000300", "沪深300");
        OBSERVED_SYMBOLS.put("513300", "华夏纳指");
        OBSERVED_SYMBOLS.put("159941", "广发纳指");
        OBSERVED_SYMBOLS.put("518880", "黄金ETF");
        OBSERVED_SYMBOLS.put("515370", "光伏ETF");
    }

    private final AppCredentials credentials;
    private final FeishuSender sender;
    private final ReminderStateStore stateStore;
    private final ReminderConditionEngine conditionEngine;
    private final boolean enabled;
    private final Clock clock;
    private final QuoteProvider quoteProvider;

    @Autowired
    public MarketObservationService(
            AppCredentials credentials,
            FeishuSender sender,
            ReminderStateStore stateStore,
            @Value("${feishu.ws.enabled:true}") boolean wsEnabled,
            @Value("${feishu.reminder.enabled:true}") boolean reminderEnabled) {
        this(credentials, sender, stateStore,
                new ReminderConditionEngine(stateStore, false, false, Map.of()),
                wsEnabled && reminderEnabled && credentials.boundChatId() != null,
                Clock.system(ChinaTradingCalendar.SHANGHAI),
                MarketObservationService::fetchLiveQuotes);
    }

    /** 离线单元测试可注入可控时钟与行情源，绝不访问外网。 */
    public MarketObservationService(
            AppCredentials credentials,
            FeishuSender sender,
            ReminderStateStore stateStore,
            boolean enabled,
            Clock clock,
            QuoteProvider quoteProvider) {
        this(credentials, sender, stateStore,
                new ReminderConditionEngine(stateStore, false, false, Map.of()),
                enabled, clock, quoteProvider);
    }

    public MarketObservationService(
            AppCredentials credentials,
            FeishuSender sender,
            ReminderStateStore stateStore,
            ReminderConditionEngine conditionEngine,
            boolean enabled,
            Clock clock,
            QuoteProvider quoteProvider) {
        this.credentials = credentials;
        this.sender = sender;
        this.stateStore = stateStore;
        this.conditionEngine = conditionEngine;
        this.enabled = enabled;
        this.clock = clock;
        this.quoteProvider = quoteProvider;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public ReminderConditionEngine conditionEngine() {
        return conditionEngine;
    }

    @Scheduled(fixedDelayString = "${feishu.reminder.poll-ms:15000}")
    public void scheduledTick() {
        if (!enabled) {
            return;
        }
        tick(ZonedDateTime.now(clock));
    }

    /** 单次时点评估（精确覆盖 09:00、10:00–14:30 每半小时、14:45–14:59 逐分钟；15:00 不补发）。 */
    public boolean tick(ZonedDateTime now) {
        if (!enabled || credentials.boundChatId() == null) {
            return false;
        }
        ZonedDateTime shanghai = now.withZoneSameInstant(ChinaTradingCalendar.SHANGHAI);
        String slot = ChinaTradingCalendar.scheduledSlot(shanghai);
        if (slot == null || shanghai.getSecond() > 50) {
            return false;
        }
        LocalDate today = shanghai.toLocalDate();
        String chatId = credentials.boundChatId();
        if (stateStore.isDelivered(today, slot)) {
            return false;
        }
        Optional<ReminderStateStore.ControlRecord> latest = stateStore.latestControl(chatId, today);
        if (latest.isPresent() && ReminderControlPolicy.suppressesRoutineReminders(latest.get().mode())) {
            return false;
        }

        String label = today.format(DAY_CN) + " · " + slot + "复核";
        String bodyText = buildObservationBody(slot, shanghai, chatId);
        boolean interactive = ChinaTradingCalendar.usesInteractiveCard(slot);
        String idemUuid = UUID.nameUUIDFromBytes(
                ("five-pools-" + today + "-" + slot).getBytes(StandardCharsets.UTF_8)).toString();
        try {
            String messageId;
            if (interactive) {
                String cardJson = buildObservationCardJson(label, bodyText, today);
                messageId = sender.sendRawCard(chatId, cardJson, idemUuid);
            } else {
                String plain = "行情观察 · 未启用买卖策略\n" + bodyText + "\n" + label + " · 回复「暂停」停催";
                messageId = sender.sendPlainText(chatId, plain, idemUuid);
            }
            stateStore.recordDelivery(today, slot, label, messageId, chatId, interactive ? "interactive" : "text");
            log.info("已发送交易日观察提醒 slot={} kind={} chatId={} msgId={}",
                    slot, interactive ? "interactive" : "text", LogSanitizer.maskId(chatId), messageId);
            return true;
        } catch (Exception e) {
            log.warn("发送交易日观察提醒失败 slot={} err={}", slot, LogSanitizer.redactSecrets(e.getMessage()));
            return false;
        }
    }

    /** 处理飞书卡片按钮点击回调（card.action.trigger），严格校验本人 open_id、原会话、当日已登记卡片。 */
    public CardFeedbackResult handleCardAction(
            String operatorOpenId, String openChatId, String openMessageId,
            String eventId, Map<String, Object> actionValue, Map<String, Object> formValue) {
        if (credentials.ownerOpenId() != null && !credentials.ownerOpenId().equals(operatorOpenId)) {
            return new CardFeedbackResult("error", "非本人私聊回调，已拒绝");
        }
        if (credentials.boundChatId() != null && !credentials.boundChatId().equals(openChatId)) {
            return new CardFeedbackResult("error", "会话不匹配，已拒绝");
        }
        if (actionValue == null || !actionValue.containsKey("control")) {
            return new CardFeedbackResult("warning", "当前卡片未绑定可执行反馈动作");
        }
        String control = String.valueOf(actionValue.get("control")).strip();
        String dayStr = String.valueOf(actionValue.getOrDefault("day", "")).strip();
        LocalDate today = ZonedDateTime.now(clock).withZoneSameInstant(ChinaTradingCalendar.SHANGHAI).toLocalDate();
        if (!today.toString().equals(dayStr) || !ReminderControlPolicy.CARD_CONTROLS.contains(control)) {
            return new CardFeedbackResult("error", "请使用今天本人私聊中的有效提醒卡");
        }
        if (!stateStore.isKnownInteractiveCard(openMessageId, openChatId, today)) {
            return new CardFeedbackResult("error", "该卡片未经登记或已过期，请直接回复文字控制");
        }
        String mode = ReminderControlPolicy.replyMode(control);
        String detail = formValue == null || formValue.isEmpty() ? null : formValue.toString();
        String key = "card:" + (eventId == null || eventId.isBlank() ? UUID.randomUUID() : eventId);
        boolean fresh = stateStore.recordControl(key, openChatId, today, mode, control, detail);
        if (!fresh) {
            return new CardFeedbackResult("info", "已处理过本次反馈");
        }
        String toast = switch (mode) {
            case "pause" -> "已暂停今日例行提醒，未修改持仓";
            case "remind" -> "已恢复今日例行提醒";
            case "done", "pending" -> "已记录「" + control + "」并停止今日重复催促，未修改持仓";
            default -> "已记录反馈「" + control + "」，未修改持仓";
        };
        return new CardFeedbackResult("info", toast);
    }

    /** 处理文字形式的提醒控制/反馈回复（零模型调用；支持金额/股数/份额与剩余数量记录）。 */
    public String handleTextControl(String messageId, String chatId, String text) {
        LocalDate today = ZonedDateTime.now(clock).withZoneSameInstant(ChinaTradingCalendar.SHANGHAI).toLocalDate();
        ReminderControlPolicy.ParsedFeedback parsed = ReminderControlPolicy.parseFeedback(text);
        String key = "msg:" + (messageId == null || messageId.isBlank() ? UUID.randomUUID() : messageId);
        stateStore.recordControl(key, chatId, today, parsed.mode(), text.strip(), parsed.formatDetail().orElse(null));
        return ReminderControlPolicy.confirmationMessage(parsed, text);
    }

    /** 供 list_tasks 等只读工具汇总当日内置观察提醒状态与未启用模块声明。 */
    public String statusSummary(String chatId) {
        LocalDate today = ZonedDateTime.now(clock).withZoneSameInstant(ChinaTradingCalendar.SHANGHAI).toLocalDate();
        boolean tradingDay = ChinaTradingCalendar.isTradingDay(today);
        Optional<ReminderStateStore.ControlRecord> latest = stateStore.latestControl(chatId, today);
        int sent = stateStore.deliveredCount(chatId, today);
        String modeDesc = latest.map(c -> c.mode() + "（" + c.label()
                + (c.detail() == null ? "" : "｜" + c.detail()) + "）").orElse("remind（默认开启）");
        return String.format(Locale.ROOT,
                "内置交易日行情观察提醒：%s｜今日(%s)%s｜当前状态=%s｜今日已发送=%d次｜时点=09:00、10:00–14:30每半小时、14:45–14:59逐分钟（15:00不补发）｜%s",
                enabled ? "已启用" : "未启用",
                today,
                tradingDay ? "交易日" : "休市日",
                modeDesc,
                sent,
                conditionEngine.statusNote());
    }

    String buildObservationBody(String slot, ZonedDateTime now, String chatId) {
        boolean midClose = ChinaTradingCalendar.isCloseSlot(slot) && !"14:45".equals(slot) && !"14:59".equals(slot);
        LocalDate today = now.toLocalDate();
        try {
            Map<String, Quote> quotes = quoteProvider.fetch();
            boolean fresh = quotes.values().stream()
                    .allMatch(q -> {
                        long age = Duration.between(q.timestamp(), now).getSeconds();
                        return age >= -120 && age <= 180;
                    });
            Map<String, Double> prevPrices = loadPreviousPrices(today, chatId);
            saveCurrentPrices(today, chatId, quotes);

            if (midClose) {
                if (!fresh) {
                    return "行情已延迟，暂不做观察对比与状态判断。";
                }
                return formatMidCloseDiff(quotes, prevPrices);
            }
            StringBuilder sb = new StringBuilder();
            sb.append("**观察范围**　仅展示公开行情。未获准策略不触发交易提醒。\n");
            if ("09:00".equals(slot)) {
                sb.append("盘前先查昨日成交和在途。下列为最近报价，非开盘价。\n");
            } else if (!fresh) {
                sb.append("行情非实时，以下仅列最近报价。\n");
            }
            sb.append("**研究关注**　南瑞核对单股含费成本，红利低波核对指数估值。两项均不能只看涨跌。\n");
            Quote nanrui = quotes.get("600406");
            Quote dividend = quotes.get("512890");
            if (nanrui != null && dividend != null) {
                ZonedDateTime earliest = nanrui.timestamp().isBefore(dividend.timestamp())
                        ? nanrui.timestamp() : dividend.timestamp();
                sb.append(String.format(Locale.ROOT,
                        "**参考行情**　国电南瑞 %.3f（%+.2f%%） · 红利低波 %.3f（%+.2f%%）  腾讯 %s",
                        nanrui.price(), nanrui.changePct(), dividend.price(), dividend.changePct(),
                        earliest.format(SHORT_TS)));
            }
            if ("14:59".equals(slot)) {
                sb.append("\n今天最后一次例行提醒。请以平台受理时间为准，无需赶单。");
                return sb.toString().replace("**", "");
            }
            return sb.toString();
        } catch (Exception e) {
            return "行情未核齐，请勿依据本条操作。（原因：" + e.getClass().getSimpleName() + "）";
        }
    }

    /** 尾盘逐分钟真实对比前后快照价格变化，绝不把「行情新鲜」误报为「策略状态未变」。 */
    private static String formatMidCloseDiff(Map<String, Quote> current, Map<String, Double> previous) {
        StringBuilder sb = new StringBuilder("尾盘观察（未启用买卖策略，仅记录行情变化）：");
        boolean anyChanged = false;
        int shown = 0;
        for (String code : List.of("600406", "512890")) {
            Quote q = current.get(code);
            if (q == null) continue;
            if (shown++ > 0) sb.append(" · ");
            Double prev = previous.get(code);
            String diffText;
            if (prev == null || prev <= 0) {
                diffText = "首次记录";
                anyChanged = true;
            } else {
                double deltaPct = (q.price() / prev - 1.0) * 100.0;
                if (Math.abs(deltaPct) < 0.005) {
                    diffText = "较上次无变化";
                } else {
                    diffText = String.format(Locale.ROOT, "较上次 %+.2f%%", deltaPct);
                    anyChanged = true;
                }
            }
            sb.append(String.format(Locale.ROOT, "%s %.3f（当日%+.2f%%，%s）",
                    q.name(), q.price(), q.changePct(), diffText));
        }
        if (!anyChanged && shown > 0) {
            sb.append("｜观察标的报价较上次快照无变化（未执行策略判断）。");
        }
        return sb.toString();
    }

    private Map<String, Double> loadPreviousPrices(LocalDate day, String chatId) {
        return stateStore.loadLastSnapshot(day, chatId)
                .map(raw -> {
                    try {
                        return JSON.readValue(raw, new TypeReference<Map<String, Double>>() {});
                    } catch (Exception e) {
                        return Map.<String, Double>of();
                    }
                })
                .orElse(Map.of());
    }

    private void saveCurrentPrices(LocalDate day, String chatId, Map<String, Quote> quotes) {
        Map<String, Double> prices = new LinkedHashMap<>();
        quotes.forEach((k, v) -> prices.put(k, v.price()));
        try {
            stateStore.saveLastSnapshot(day, chatId, JSON.writeValueAsString(prices));
        } catch (Exception e) {
            log.debug("保存行情快照失败: {}", e.getMessage());
        }
    }

    static String buildObservationCardJson(String label, String text, LocalDate day) {
        Map<String, Object> card = Map.of(
                "config", Map.of("enable_forward", false, "wide_screen_mode", true),
                "header", Map.of(
                        "template", "blue",
                        "title", Map.of("tag", "plain_text", "content", "行情观察 · 未启用买卖策略")),
                "elements", List.of(
                        Map.of("tag", "div", "text", Map.of("tag", "lark_md", "content", text)),
                        Map.of("tag", "note", "elements", List.of(Map.of(
                                "tag", "plain_text",
                                "content", label + " · 仅控制提醒，未代下单。也可回复「暂停」或直接提问。"))),
                        Map.of("tag", "action", "actions", List.of(
                                Map.of("tag", "button",
                                        "text", Map.of("tag", "plain_text", "content", "暂停提醒"),
                                        "value", Map.of("control", "暂停提醒", "day", day.toString())),
                                Map.of("tag", "button",
                                        "text", Map.of("tag", "plain_text", "content", "继续提醒"),
                                        "value", Map.of("control", "继续提醒", "day", day.toString()))
                        ))
                )
        );
        try {
            return JSON.writeValueAsString(card);
        } catch (Exception e) {
            throw new IllegalStateException("序列化观察提醒卡片失败", e);
        }
    }

    private static Map<String, Quote> fetchLiveQuotes() throws Exception {
        String ids = String.join(",", OBSERVED_SYMBOLS.keySet().stream()
                .map(code -> (code.startsWith("15") ? "sz" : "sh") + code)
                .toList());
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://qt.gtimg.cn/q=" + ids))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        HttpResponse<byte[]> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("腾讯行情 HTTP " + resp.statusCode());
        }
        String body = new String(resp.body(), GBK);
        Map<String, Quote> result = new LinkedHashMap<>();
        for (String line : body.split("\\R")) {
            if (line.isBlank()) continue;
            String[] fields = line.split("~");
            if (fields.length < 33) continue;
            String code = fields[2];
            if (!OBSERVED_SYMBOLS.containsKey(code)) continue;
            double price = Double.parseDouble(fields[3]);
            double prev = Double.parseDouble(fields[4]);
            double change = Double.parseDouble(fields[32]);
            if (!(price > 0 && prev > 0 && Double.isFinite(change)
                    && Math.abs(100.0 * (price / prev - 1.0) - change) < 0.05)) {
                throw new IllegalStateException("行情涨跌幅校验不通过: " + code);
            }
            ZonedDateTime ts = LocalDateTime.parse(fields[30], TS_FMT).atZone(ChinaTradingCalendar.SHANGHAI);
            result.put(code, new Quote(code, OBSERVED_SYMBOLS.get(code), ts, price, change));
        }
        if (result.size() < 2) {
            throw new IllegalStateException("行情返回不完整");
        }
        return result;
    }

    @FunctionalInterface
    public interface QuoteProvider {
        Map<String, Quote> fetch() throws Exception;
    }

    public record Quote(String code, String name, ZonedDateTime timestamp, double price, double changePct) {}

    public record CardFeedbackResult(String toastType, String toastContent) {}
}
