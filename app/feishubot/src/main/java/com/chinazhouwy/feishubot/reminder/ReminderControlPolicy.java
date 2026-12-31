package com.chinazhouwy.feishubot.reminder;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 飞书观察提醒与反馈状态机规则（与 my-quant close_window.py / feishu_inbox.py / reminders.py 保持一致）。
 * 支持全局控制（scope=ALL）与单标的独立反馈（scope=标的代码），所有反馈仅控制提醒与记录反馈状态，绝不修改实盘持仓。
 */
public final class ReminderControlPolicy {
    public static final String GLOBAL_SCOPE = "ALL";

    private static final Pattern STRIP_PUNCT = Pattern.compile("[\\s，,。！!；;]+");
    private static final Pattern SYMBOL_PREFIX = Pattern.compile(
            "^(?:(600406|512890|000300|513300|513100|159941|518880|515370)|国电南瑞|南瑞|红利低波|沪深300|华夏纳指|国泰纳指|广发纳指|黄金ETF|光伏ETF)");
    private static final Pattern DONE_PATTERN = Pattern.compile(
            "(?:我)?(?:已经|已)?(?:按(?:照)?(?:要求|建议))?(?:操作|执行|处理|成交|买入|卖出|做|完成|买|卖)(?:好|完|完成)?(?:了)?(?:([0-9]{1,12}(?:\\.[0-9]{1,4})?)([元股份]))?(?:(?:均价|成交价|价格)([0-9]{1,8}(?:\\.[0-9]{1,4})?))?");
    private static final Pattern PARTIAL_PATTERN = Pattern.compile(
            "(?:我)?(?:已)?部分成交(?:了)?(?:([0-9]{1,12}(?:\\.[0-9]{1,4})?)([元股份]))?(?:(?:均价|成交价|价格)([0-9]{1,8}(?:\\.[0-9]{1,4})?))?(?:(?:剩余|还剩|余)([0-9]{1,12}(?:\\.[0-9]{1,4})?)([元股份]))?(?:(?:计划|总共|目标)([0-9]{1,12}(?:\\.[0-9]{1,4})?)([元股份]))?");
    private static final Pattern PENDING_PATTERN = Pattern.compile(
            "(?:我)?(?:已)?(?:下单待确认|已下单待确认|下单|委托|挂单|待确认|已报)(?:了)?(?:([0-9]{1,12}(?:\\.[0-9]{1,4})?)([元股份]))?(?:(?:均价|成交价|价格)([0-9]{1,8}(?:\\.[0-9]{1,4})?))?(?:(?:剩余|还剩|余)([0-9]{1,12}(?:\\.[0-9]{1,4})?)([元股份]))?");

    private static final Map<String, String> ALIAS_TO_CODE = Map.of(
            "国电南瑞", "600406", "南瑞", "600406",
            "红利低波", "512890", "沪深300", "000300",
            "华夏纳指", "513300", "国泰纳指", "513100",
            "广发纳指", "159941", "黄金ETF", "518880", "光伏ETF", "515370"
    );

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

    /** 解析文本控制或反馈（支持分标的 scope、成交金额/股数/份额、成交价格与剩余数量；普通研究问题返回 mode=review）。 */
    public static ParsedFeedback parseFeedback(String text) {
        if (text == null || text.isBlank()) {
            return new ParsedFeedback("review", GLOBAL_SCOPE, null, null, null, null, null);
        }
        String normalized = STRIP_PUNCT.matcher(text).replaceAll("");
        String scope = GLOBAL_SCOPE;
        String rest = normalized;
        Matcher sym = SYMBOL_PREFIX.matcher(normalized);
        if (sym.find()) {
            String token = sym.group(0);
            String candidateRest = normalized.substring(sym.end());
            if (!candidateRest.isEmpty()) {
                String resolved = sym.group(1) != null ? sym.group(1) : ALIAS_TO_CODE.getOrDefault(token, GLOBAL_SCOPE);
                scope = resolved;
                rest = candidateRest;
            }
        }
        if (RESUME_WORDS.contains(rest)) return new ParsedFeedback("remind", scope, null, null, null, null, null);
        if (WAIT_WORDS.contains(rest)) return new ParsedFeedback("wait", scope, null, null, null, null, null);
        if (PAUSE_WORDS.contains(rest)) return new ParsedFeedback("pause", scope, null, null, null, null, null);
        if (DONE_WORDS.contains(rest)) return new ParsedFeedback("done", scope, null, null, null, null, null);

        Matcher partM = PARTIAL_PATTERN.matcher(rest);
        if (partM.matches()) {
            BigDecimal filled = parseNum(partM.group(1));
            String filledUnit = partM.group(2);
            BigDecimal price = parseNum(partM.group(3));
            BigDecimal remaining = parseNum(partM.group(4));
            String remUnit = partM.group(5);
            BigDecimal planned = parseNum(partM.group(6));
            String planUnit = partM.group(7);
            if (remaining == null && planned != null && filled != null && (filledUnit == null || planUnit == null || filledUnit.equals(planUnit))) {
                remaining = planned.subtract(filled).max(BigDecimal.ZERO);
                remUnit = planUnit != null ? planUnit : filledUnit;
            }
            if (remaining != null && remaining.compareTo(BigDecimal.ZERO) == 0 && filled != null && filled.compareTo(BigDecimal.ZERO) > 0) {
                return new ParsedFeedback("done", scope, filled, filledUnit, BigDecimal.ZERO, remUnit, price);
            }
            return new ParsedFeedback("partial", scope, filled, filledUnit, remaining, remUnit, price);
        }
        Matcher doneM = DONE_PATTERN.matcher(rest);
        if (doneM.matches()) {
            return new ParsedFeedback("done", scope,
                    parseNum(doneM.group(1)), doneM.group(2),
                    null, null, parseNum(doneM.group(3)));
        }
        Matcher pendM = PENDING_PATTERN.matcher(rest);
        if (pendM.matches()) {
            return new ParsedFeedback("pending", scope,
                    parseNum(pendM.group(1)), pendM.group(2),
                    parseNum(pendM.group(4)), pendM.group(5),
                    parseNum(pendM.group(3)));
        }
        return new ParsedFeedback("review", GLOBAL_SCOPE, null, null, null, null, null);
    }

    /** 基于已有单事项记录重算部分成交后的剩余量与累计成交量（若余量归零则自动转为 done）。 */
    public static ParsedFeedback mergeWithPrevious(ParsedFeedback current, ReminderStateStore.ItemState previous) {
        if (!"partial".equals(current.mode()) || previous == null) {
            return current;
        }
        BigDecimal prevFilled = parseNum(previous.filledAmount());
        BigDecimal prevRem = parseNum(previous.remainingAmount());
        BigDecimal filled = current.filledAmount();
        String filledUnit = current.filledUnit() != null ? current.filledUnit() : previous.filledUnit();
        BigDecimal rem = current.remainingAmount();
        String remUnit = current.remainingUnit() != null ? current.remainingUnit() : previous.remainingUnit();
        if (rem == null && prevRem != null && filled != null
                && (filledUnit == null || remUnit == null || filledUnit.equals(remUnit))) {
            rem = prevRem.subtract(filled).max(BigDecimal.ZERO);
            if (remUnit == null) remUnit = filledUnit;
        }
        BigDecimal totalFilled = filled;
        if (prevFilled != null && filled != null
                && (previous.filledUnit() == null || filledUnit == null || previous.filledUnit().equals(filledUnit))) {
            totalFilled = prevFilled.add(filled);
        }
        String nextMode = (rem != null && rem.compareTo(BigDecimal.ZERO) == 0 && totalFilled != null && totalFilled.compareTo(BigDecimal.ZERO) > 0)
                ? "done"
                : "partial";
        return new ParsedFeedback(nextMode, current.scope(), totalFilled, filledUnit, rem, remUnit,
                current.fillPrice() != null ? current.fillPrice() : parseNum(previous.fillPrice()));
    }

    /** 返回模式：remind / pause / done / partial / pending / wait / review。 */
    public static String replyMode(String text) {
        return parseFeedback(text).mode();
    }

    /** 是否为纯提醒控制/反馈指令（无需调用大模型，直接确定性落库并回复）。 */
    public static boolean isDirectControlReply(String text) {
        return !"review".equals(replyMode(text));
    }

    /** 当日最新状态为 pause / done / pending 时停止该作用域后续例行催促；remind / wait / partial 继续提醒。 */
    public static boolean suppressesRoutineReminders(String mode) {
        return "pause".equals(mode) || "done".equals(mode) || "pending".equals(mode);
    }

    public static String confirmationMessage(ParsedFeedback fb, String rawText) {
        String scopeDesc = GLOBAL_SCOPE.equals(fb.scope()) ? "今日例行" : ("标的 " + fb.scope() + " ");
        String amountNote = fb.formatDetail().map(d -> "（" + d + "）").orElse("");
        String isolationNote = GLOBAL_SCOPE.equals(fb.scope())
                ? ""
                : "；其他独立标的提醒不受影响";
        return switch (fb.mode()) {
            case "pause" -> "已暂停" + scopeDesc + "行情观察提醒（仅控制提醒，未修改持仓" + isolationNote + "）。回复「继续提醒」可随时恢复。";
            case "remind" -> "已恢复" + scopeDesc + "交易时段行情观察提醒（盘前 09:00、盘中每半小时、尾盘 14:45–14:59）。";
            case "done" -> "已记录" + scopeDesc + "反馈「" + rawText.strip() + "」" + amountNote
                    + "并停止该事项今日重复提醒（仅记账控制提醒，未修改实盘持仓" + isolationNote + "）。";
            case "partial" -> "已记录" + scopeDesc + "部分成交反馈「" + rawText.strip() + "」" + amountNote
                    + "，已更新剩余关注量并保持后续提醒（仅记账控制提醒，未修改实盘持仓" + isolationNote + "）。";
            case "pending" -> "已记录" + scopeDesc + "待确认反馈「" + rawText.strip() + "」" + amountNote
                    + "（区分于已完全成交，已禁止重复下单提示并暂缓该事项催促，未修改实盘持仓" + isolationNote + "）。";
            case "wait" -> "已记录" + scopeDesc + "反馈「" + rawText.strip() + "」，保持原观察提醒状态；回复「暂停提醒」可随时停催。";
            default -> "已收到反馈。";
        };
    }

    private static BigDecimal parseNum(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return new BigDecimal(raw);
    }

    public record ParsedFeedback(
            String mode,
            String scope,
            BigDecimal filledAmount,
            String filledUnit,
            BigDecimal remainingAmount,
            String remainingUnit,
            BigDecimal fillPrice
    ) {
        public Optional<String> formatDetail() {
            StringBuilder sb = new StringBuilder();
            if (filledAmount != null && filledUnit != null) {
                sb.append("累计=").append(filledAmount.stripTrailingZeros().toPlainString()).append(filledUnit);
            }
            if (fillPrice != null) {
                if (!sb.isEmpty()) sb.append("，");
                sb.append("价格=").append(fillPrice.stripTrailingZeros().toPlainString());
            }
            if (remainingAmount != null && remainingUnit != null) {
                if (!sb.isEmpty()) sb.append("，");
                sb.append("剩余=").append(remainingAmount.stripTrailingZeros().toPlainString()).append(remainingUnit);
            }
            return sb.isEmpty() ? Optional.empty() : Optional.of(sb.toString());
        }
    }
}
