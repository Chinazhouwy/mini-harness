package com.chinazhouwy.feishubot.messaging;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

/** Private chat commands only. Never provide account rows to model tools or session history. */
record PortfolioLedger(Path file) {
    private static final String POOL = "天天基金|支付宝|理财通|东方财富|券商二";
    private static final Pattern QUERY = Pattern.compile(
            "(最新持仓|我的持仓|基金持仓|持仓明细|每日明细|每日操作|今日操作|成交记录|查持仓|查操作)"
            + "(?:\\s*(\\d{4}-\\d{2}-\\d{2}))?(?:\\s*(" + POOL + "|\\d{6}))?[？?]?");
    private static final Pattern TRADE = Pattern.compile("记成交\\s+(\\d{4}-\\d{2}-\\d{2})\\s+(" + POOL
            + ")\\s+(\\d{6})\\s+(买入|卖出|申购|赎回)\\s+(\\d{1,12}(?:\\.\\d{1,6})?)"
            + "\\s+(\\d{1,12}(?:\\.\\d{1,2})?)\\s+([A-Za-z0-9_-]{1,32})");
    private static final String HELP = "可发「分析我的持仓」「分析持仓 支付宝」「最新估值」「每日估值 YYYY-MM-DD」。查账可发「最新持仓」「持仓明细 支付宝」「每日明细 YYYY-MM-DD」「每日操作 YYYY-MM-DD」。"
            + "\n仅记已确认的成交，格式为「记成交 确认日期 平台 六位代码 买入或卖出 份额 成交金额 自定义编号」。同日同平台编号不能重复。";

    private static final Pattern REVIEW = Pattern.compile(
            "(?:帮我|请)?(?:分析|评估|复盘)(?:一下|下)?(?:我的|我)?(?:基金)?持仓(?:情况|风险)?(?:\\s*(" + POOL + "))?[？?。]?");
    private static final Pattern MARKS = Pattern.compile("(?:最新估值|每日估值)(?:\\s*(\\d{4}-\\d{2}-\\d{2}))?(?:\\s*(" + POOL + "|\\d{6}))?");

    static boolean isReview(String text) {
        return REVIEW.matcher(text).matches();
    }

    static boolean accepts(String text) {
        return isReview(text) || MARKS.matcher(text).matches() || text.startsWith("记成交") || text.equals("持仓帮助") || QUERY.matcher(text).matches()
                || text.matches("(?:看下|看看|查询|查一下|查看)?我?的?(?:基金)?持仓(?:情况|明细|有哪些|是多少)?[？?]?");
    }

    String reply(String text) throws SQLException {
        if (text.equals("持仓帮助")) return HELP;
        if (!Files.isRegularFile(file)) return "个人账本尚未导入，无法查账或记账。";
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file.toUri() + "?mode=rw")) {
            if (text.startsWith("记成交")) return recordTrade(db, text);
            var marks = MARKS.matcher(text);
            if (marks.matches()) return marks(db, marks.group(1), marks.group(2));
            var q = QUERY.matcher(text);
            if (!q.matches()) return positions(db, null, null, false);
            String day = q.group(2);
            if (day != null) LocalDate.parse(day);
            String filter = q.group(3);
            String cmd = q.group(1);
            if (cmd.contains("操作") || cmd.equals("成交记录")) {
                return operations(db, day == null ? LocalDate.now(ZoneId.of("Asia/Shanghai")).toString() : day, filter);
            }
            if (cmd.equals("每日明细") && day == null) return HELP;
            return positions(db, day, filter, day != null || filter != null || cmd.contains("明细"));
        } catch (DateTimeParseException e) {
            return "日期无效，请使用 YYYY-MM-DD。";
        }
    }

    private static String money(long cents) {
        return BigDecimal.valueOf(cents, 2).toPlainString();
    }

    private static String positions(Connection db, String day, String filter, boolean detail) throws SQLException {
        String table = day == null ? "latest_positions" : "daily_positions";
        String fields = detail ? "*" : "pool,day,count(*) n,sum(value_cents) value_cents,"
                + "sum(profit_cents) profit_cents,count(*)-count(profit_cents) missing";
        String sql = "SELECT " + fields + " FROM " + table
                + " WHERE (? IS NULL OR day=?) AND (? IS NULL OR pool=? OR code=?)"
                + (detail ? "" : " GROUP BY pool,day") + " ORDER BY pool,value_cents DESC";
        var out = new StringBuilder();
        try (var st = db.prepareStatement(sql)) {
            st.setString(1, day);
            st.setString(2, day);
            for (int i = 3; i <= 5; i++) st.setString(i, filter);
            try (var r = st.executeQuery()) {
                while (r.next()) {
                    out.append("\n**").append(r.getString("pool")).append(" · ").append(r.getString("day")).append("** ");
                    if (detail) out.append(r.getString("code")).append(" ").append(r.getString("name"));
                    else out.append(r.getInt("n")).append("笔");
                    out.append("\n市值 ").append(money(r.getLong("value_cents"))).append(" · 盈亏 ");
                    long pnl = r.getLong("profit_cents");
                    out.append(r.wasNull() ? "未知" : money(pnl));
                    if (detail) {
                        if (r.getString("shares") != null) out.append(" · 数量 ").append(r.getString("shares"));
                        if (r.getString("nav_day") != null) out.append(" · 净值日 ").append(r.getString("nav_day"));
                        out.append(" · ").append(r.getString("source"));
                    } else if (r.getInt("missing") > 0) {
                        out.append("（另有").append(r.getInt("missing")).append("笔未知）");
                    }
                    out.append("\n");
                }
            }
        }
        if (out.isEmpty()) return "没有匹配的持仓快照，不能据此判定空仓。";
        return (day == null ? "**各平台最近快照**" : "**当日已导入明细**") + out
                + "\n金额单位为元。基金E账户盈亏按旧成本估算，券商新图按收图日，券商二名称待核。未合并另记的成交。\n发送「持仓帮助」查看命令。";
    }

    private static String operations(Connection db, String day, String filter) throws SQLException {
        var out = new StringBuilder();
        try (var st = db.prepareStatement("SELECT * FROM daily_operations WHERE day=? AND (? IS NULL OR pool=? OR code=?) ORDER BY pool,ref")) {
            st.setString(1, day);
            for (int i = 2; i <= 4; i++) st.setString(i, filter);
            try (var r = st.executeQuery()) {
                while (r.next()) {
                    out.append("\n").append(r.getString("pool")).append(" ").append(r.getString("code"))
                            .append(" ").append(r.getString("side")).append(" 数量 ").append(r.getString("shares"))
                            .append(" · ").append(money(r.getLong("amount_cents"))).append(" 元 · 编号 ").append(r.getString("ref"));
                }
            }
        }
        return day + (out.isEmpty() ? " 未登记匹配的成交，实际操作未知。" : " 已登记操作" + out);
    }

    private static String recordTrade(Connection db, String text) throws SQLException {
        var m = TRADE.matcher(text);
        if (!m.matches()) return HELP;
        if (LocalDate.parse(m.group(1)).isAfter(LocalDate.now(ZoneId.of("Asia/Shanghai")))
                || new BigDecimal(m.group(5)).signum() <= 0 || new BigDecimal(m.group(6)).signum() <= 0) {
            return "只登记已确认成交，日期不能是未来，份额和金额须大于零。";
        }
        try (var st = db.prepareStatement("INSERT INTO daily_operations(day,pool,code,side,shares,amount_cents,ref,source)"
                + " VALUES(?,?,?,?,?,?,?,'本人私聊') ON CONFLICT(pool,day,ref) DO NOTHING")) {
            for (int i = 1; i <= 5; i++) st.setString(i, m.group(i));
            st.setLong(6, new BigDecimal(m.group(6)).movePointRight(2).longValueExact());
            st.setString(7, m.group(7));
            return st.executeUpdate() == 1 ? "已登记成交。仅记账，未下单，持仓以之后导入的快照为准。"
                    : "同平台当日编号已存在，未重复写入，请核对当日操作。";
        }
    }

    private static String marks(Connection db, String day, String filter) throws SQLException {
        if (day != null) LocalDate.parse(day);
        var out = new StringBuilder();
        try (var st = db.prepareStatement("""
                SELECT m.*,p.name FROM daily_marks m JOIN daily_positions p
                  ON p.day=m.snapshot_day AND p.pool=m.pool AND p.code=m.code AND p.sub=m.sub AND p.share_class=m.share_class
                WHERE run_day=coalesce(?,(SELECT max(run_day) FROM daily_marks))
                  AND (? IS NULL OR m.pool=? OR m.code=?) ORDER BY m.pool,estimate_cents DESC""")) {
            st.setString(1, day);
            for (int i=2; i<=4; i++) st.setString(i, filter);
            try (var r = st.executeQuery()) {
                String pool = "";
                while (r.next()) {
                    if (!pool.equals(r.getString("pool"))) {
                        pool = r.getString("pool");
                        out.append("\n**").append(pool).append(" · 快照 ").append(r.getString("snapshot_day"))
                                .append(" · 估算日 ").append(r.getString("run_day")).append("**\n");
                    }
                    out.append(r.getString("code")).append(" ").append(r.getString("name")).append(" · ");
                    long cents = r.getLong("estimate_cents");
                    if (r.wasNull()) out.append(r.getString("reason"));
                    else out.append(money(cents)).append("元 · 行情 ").append(r.getString("price_day"));
                    out.append("\n");
                }
            }
        }
        return out.isEmpty() ? "没有匹配的估值记录。" : "按原份额估算，未确认交易、分红和份额变化。\n" + out;
    }

    record Report(String facts, String bands) {}

    Report report(String command) throws SQLException {
        var match = REVIEW.matcher(command);
        if (!match.matches()) throw new IllegalArgumentException("分析命令无效");
        var facts = new StringBuilder();
        var bands = new StringBuilder();
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file.toUri() + "?mode=ro");
             var st = db.prepareStatement("""
                WITH ranked AS (
                    SELECT p.*,m.estimate_cents,m.price_day,row_number() OVER(PARTITION BY p.pool ORDER BY profit_cents IS NULL,profit_cents,p.code) AS rank,
                    EXISTS(SELECT 1 FROM daily_operations o WHERE o.pool=p.pool AND o.day>=p.day) AS pending
                    FROM latest_positions p LEFT JOIN daily_marks m
                      ON p.pool=m.pool AND p.code=m.code AND p.sub=m.sub AND p.share_class=m.share_class
                      AND m.snapshot_day=p.day AND m.run_day=(SELECT max(run_day) FROM daily_marks)
                    WHERE (? IS NULL OR p.pool=?))
                SELECT pool,day,sum(value_cents) total,max(value_cents) biggest,
                    count(*)-count(profit_cents) missing,min(profit_cents) worst,
                    sum(CASE WHEN profit_cents<0 THEN -profit_cents ELSE 0 END) losses,
                    max(CASE WHEN rank=1 THEN name END) worst_name,max(pending) pending,
                    count(estimate_cents) marked,count(*) n,min(price_day) oldest,max(price_day) newest,
                    sum(estimate_cents-value_cents) delta
                FROM ranked GROUP BY pool,day ORDER BY pool""")) {
            st.setString(1, match.group(1));
            st.setString(2, match.group(1));
            try (var r = st.executeQuery()) {
                int i = 0;
                while (r.next()) {
                    String id = "池" + ++i;
                    long worst = r.getLong("worst"), total = r.getLong("total");
                    double share = total == 0 ? 0 : r.getLong("biggest") * 100.0 / total;
                    int missing = r.getInt("missing");
                    boolean pending = r.getBoolean("pending");
                    facts.append(id).append(" · ").append(r.getString("pool")).append(" ").append(r.getString("day"))
                            .append(" 最大单仓占比约").append(Math.round(share)).append("%");
                    if (worst < 0) facts.append("，已知亏损最大 ").append(r.getString("worst_name")).append(" ").append(money(worst)).append("元");
                    if (missing > 0) facts.append("，").append(missing).append("笔成本未知");
                    int marked = r.getInt("marked");
                    long delta = r.getLong("delta");
                    if (pending) facts.append("，成交待对账，暂不比较");
                    else if (marked > 0) facts.append("，可估").append(marked).append("/").append(r.getInt("n"))
                            .append("笔相对快照变化 ").append(money(delta)).append("元（行情 ")
                            .append(r.getString("oldest")).append(" 至 ").append(r.getString("newest")).append("）");
                    else facts.append("，无可比估值");
                    facts.append("\n");
                    bands.append(id).append(" 最大单仓").append(share>=50 ? "至少五成" : share>=25 ? "二成半至五成" : "低于二成半")
                            .append(worst>=0 ? " 无已知浮亏" : -worst*2>=r.getLong("losses") ? " 单笔占已知浮亏至少一半" : " 亏损分散")
                            .append(pending || marked == 0 ? " 缺可比估值" : delta < 0 ? " 可估部分低于快照" : delta > 0 ? " 可估部分高于快照" : " 可估部分持平")
                            .append(missing>0 ? " 成本有缺失" : "").append(pending ? " 成交待核" : "").append("\n");
                }
            }
        }
        return new Report(facts.isEmpty() ? "无匹配持仓。" : facts + "按最近持仓快照，含旧成本估算，变化非单日收益。查看行情重估请发「最新估值」。", bands.toString());
    }
}
