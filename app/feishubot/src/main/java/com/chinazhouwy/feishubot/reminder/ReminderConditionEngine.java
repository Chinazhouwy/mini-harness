package com.chinazhouwy.feishubot.reminder;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 盘中条件触发即时提醒与夜间重大风险（含纳指/黄金剧烈波动）监控框架。
 *
 * <p>严格遵守授权红线：
 * <ul>
 *   <li>未获用户明确确认的交易规则与风险阈值默认保持 {@code enabled=false}，绝不擅自启用。</li>
 *   <li>启用后采用边沿触发（首次满足即提醒、持续满足不重复催促、解除后可再次触发），状态持久化于 SQLite。</li>
 * </ul>
 */
public final class ReminderConditionEngine {
    public static final Set<String> ALLOWED_RISK_CATEGORIES = Set.of("账户损失线", "持仓重大利空", "市场剧烈波动");

    private final ReminderStateStore stateStore;
    private final boolean conditionAlertsEnabled;
    private final boolean nightRiskAlertsEnabled;
    private final Map<String, Double> volatilityThresholdsPct;

    public ReminderConditionEngine(ReminderStateStore stateStore,
                                   boolean conditionAlertsEnabled,
                                   boolean nightRiskAlertsEnabled,
                                   Map<String, Double> volatilityThresholdsPct) {
        this.stateStore = stateStore;
        this.conditionAlertsEnabled = conditionAlertsEnabled;
        this.nightRiskAlertsEnabled = nightRiskAlertsEnabled;
        this.volatilityThresholdsPct = volatilityThresholdsPct == null
                ? Map.of() : Map.copyOf(volatilityThresholdsPct);
    }

    public boolean isConditionAlertsEnabled() {
        return conditionAlertsEnabled;
    }

    public boolean isNightRiskAlertsEnabled() {
        return nightRiskAlertsEnabled;
    }

    /** 盘中条件边沿触发评估；未启用或行情过期时严禁触发。 */
    public List<String> evaluateConditions(boolean quotesFresh, boolean routinePaused, Set<String> satisfiedConditions) {
        if (!conditionAlertsEnabled || !quotesFresh || routinePaused) {
            return List.of();
        }
        Set<String> newly = stateStore.syncActiveTriggers("condition",
                satisfiedConditions == null ? Set.of() : satisfiedConditions);
        return newly.stream().sorted().toList();
    }

    /** 夜间重大风险与纳指/黄金剧烈波动评估；仅在显式启用且阈值已约定时才触发，且同样边沿去重。 */
    public List<String> evaluateNightRisks(boolean quotesFresh,
                                           Map<String, String> namedRisks,
                                           Map<String, Double> assetMovePct) {
        if (!nightRiskAlertsEnabled) {
            return List.of();
        }
        Set<String> active = new LinkedHashSet<>();
        if (namedRisks != null) {
            for (var e : namedRisks.entrySet()) {
                if (!ALLOWED_RISK_CATEGORIES.contains(e.getValue())) {
                    throw new IllegalArgumentException("未约定的风险类别: " + e.getValue());
                }
                if (quotesFresh || "持仓重大利空".equals(e.getValue())) {
                    active.add("风险/" + e.getValue() + "/" + e.getKey());
                }
            }
        }
        if (quotesFresh && assetMovePct != null) {
            for (var th : volatilityThresholdsPct.entrySet()) {
                Double threshold = th.getValue();
                Double move = assetMovePct.get(th.getKey());
                if (threshold != null && threshold > 0 && move != null && Math.abs(move) >= threshold) {
                    active.add("风险/市场剧烈波动/" + th.getKey());
                }
            }
        }
        Set<String> newly = stateStore.syncActiveTriggers("night_risk", Collections.unmodifiableSet(active));
        return newly.stream().sorted().toList();
    }

    public String statusNote() {
        return "条件触发即时提醒=" + (conditionAlertsEnabled ? "已启用" : "未启用（尚无获准交易规则）")
                + "；夜间重大风险与纳指/黄金剧烈波动监控="
                + (nightRiskAlertsEnabled ? "已启用" : "未启用（尚未约定具体阈值）");
    }
}
