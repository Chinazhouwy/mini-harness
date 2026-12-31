package com.chinazhouwy.feishubot.reminder;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 飞书观察提醒与反馈状态机规则（与 my-quant close_window.py / feishu_inbox.py / reminders.py 保持一致）。
 * 所有反馈仅控制提醒与记录反馈状态，绝不修改券商持仓或发起实盘下单。
 */
public final class ReminderControlPolicy {
    private static final Pattern STRIP_PUNCT = Pattern.compile("[\\s，,。！!]+");
    private static final Pattern DONE_PATTERN = Pattern.compile(
            "(?:我)?(?:已经|已)?(?:按(?:照)?(?:要求|建议))?(?:操作|执行|处理|成交|买入|卖出|做|完成|买|卖)(?:好|完|完成)?(?:了)?(?:([0-9]{1,12}(?:\\.[0-9]{1,4})?)([元股份]))?");
    private static final Pattern PENDING_PATTERN = Pattern.compile(
            "(?:已)?(?:部分成交|下单|下单待确认|委托|挂单|待确认|已报)(?:了)?(?:([0-9]{1,12}(?:\\.[0-9]{1,4})?)([元股份]))?(?:[,，；;]?剩余([0-9]{1,12}(?:\\.[0-9]{1,4})?)([元股份]))?");

    public static final Set<String> RESUME_WORDS = Set.of("恢复提醒", "继续提醒", "恢复尾盘提醒", "继续推送");
    public static final Set<String> WAIT_WORDS = Set.of("还没做", "没操作", "还没操作", "未操作", "还未操作", "未完成", "还没完成");
    public static final Set<String> DONE_WORDS = Set.of("搞定", "搞定了", "全部成交", "完成了", "已完成", "已成交");
    public static final Set<String> PAUSE_WORDS = Set.of(
            "停止", "停", "关闭提醒", "别再提醒", "别催了", "不用提醒了", "暂停",
            "不用再提醒了", "停止推送", "停止提醒", "暂停提醒", "取消提醒", "今天不操作", "不做了"
    );
    public static final Set<String> CARD_CONTROLS = Set.of(
            "暂停提醒", "继续提醒", "已成交", "已完成", "部分成交", "已下单待确认", "没操作"
    );

    private ReminderControlPolicy() {}

    /** 解析文本控制或反馈（支持成交数量/金额与剩余挂单解析；普通研究问题返回 mode=review）。 */
    public static ParsedFeedback parseFeedback(String text) {
        if (text == null || text.isBlank()) {
            return new ParsedFeedback("review", null, null, null, null);
        }
        String normalized = STRIP_PUNCT.matcher(text).replaceAll("");
        if (RESUME_WORDS.contains(normalized)) return new ParsedFeedback("remind", null, null, null, null);
        if (WAIT_WORDS.contains(normalized)) return new ParsedFeedback("wait", null, null, null, null);
        if (PAUSE_WORDS.contains(normalized)) return new ParsedFeedback("pause", null, null, null, null);
        if (DONE_WORDS.contains(normalized)) return new ParsedFeedback("done", null, null, null, null);

        Matcher doneM = DONE_PATTERN.matcher(normalized);
        if (doneM.matches()) {
            return new ParsedFeedback("done", parseNum(doneM.group(1)), doneM.group(2), null, null);
        }
        Matcher pendM = PENDING_PATTERN.matcher(normalized);
        if (pendM.matches()) {
            return new ParsedFeedback("pending",
                    parseNum(pendM.group(1)), pendM.group(2),
                    parseNum(pendM.group(3)), pendM.group(4));
        }
        return new ParsedFeedback("review", null, null, null, null);
    }

    /** 返回模式：remind / pause / done / pending / wait / review。 */
    public static String replyMode(String text) {
        return parseFeedback(text).mode();
    }

    /** 是否为纯提醒控制/反馈指令（无需调用大模型，直接确定性落库并回复）。 */
    public static boolean isDirectControlReply(String text) {
        return !"review".equals(replyMode(text));
    }

    /** 当日最新状态为 pause / done / pending 时停止后续例行催促；remind / wait 继续提醒。 */
    public static boolean suppressesRoutineReminders(String mode) {
        return "pause".equals(mode) || "done".equals(mode) || "pending".equals(mode);
    }

    public static String confirmationMessage(ParsedFeedback fb, String rawText) {
        String amountNote = fb.formatDetail().map(d -> "（" + d + "）").orElse("");
        return switch (fb.mode()) {
            case "pause" -> "已暂停今日例行行情观察提醒（仅控制提醒，未修改持仓）。回复「继续提醒」可随时恢复。";
            case "remind" -> "已恢复今日交易时段例行行情观察提醒（盘前 09:00、盘中每半小时、尾盘 14:45–14:59）。";
            case "done" -> "已记录今日反馈「" + rawText.strip() + "」" + amountNote + "并停止今日重复提醒（仅记账控制提醒，未修改实盘持仓）。";
            case "pending" -> "已记录今日反馈「" + rawText.strip() + "」" + amountNote + "并暂缓今日重复催促（仅记录状态，未修改实盘持仓）。";
            case "wait" -> "已记录今日反馈「" + rawText.strip() + "」，今日后续观察提醒保持开启；回复「暂停提醒」可随时停催。";
            default -> "已收到反馈。";
        };
    }

    private static BigDecimal parseNum(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return new BigDecimal(raw);
    }

    public record ParsedFeedback(
            String mode,
            BigDecimal filledAmount,
            String filledUnit,
            BigDecimal remainingAmount,
            String remainingUnit
    ) {
        public Optional<String> formatDetail() {
            StringBuilder sb = new StringBuilder();
            if (filledAmount != null && filledUnit != null) {
                sb.append("累计=").append(filledAmount.stripTrailingZeros().toPlainString()).append(filledUnit);
            }
            if (remainingAmount != null && remainingUnit != null) {
                if (!sb.isEmpty()) sb.append("，");
                sb.append("剩余=").append(remainingAmount.stripTrailingZeros().toPlainString()).append(remainingUnit);
            }
            return sb.isEmpty() ? Optional.empty() : Optional.of(sb.toString());
        }
    }
}
