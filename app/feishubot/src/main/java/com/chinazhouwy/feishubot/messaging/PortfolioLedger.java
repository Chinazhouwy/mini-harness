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
    private static final String HELP = "查账可发「最新持仓」「持仓明细 支付宝」「每日明细 YYYY-MM-DD」「每日操作 YYYY-MM-DD」。"
            + "\n仅记已确认的成交，格式为「记成交 确认日期 平台 六位代码 买入或卖出 份额 成交金额 自定义编号」。同日同平台编号不能重复。";

    static boolean accepts(String text) {
        return text.startsWith("记成交") || text.equals("持仓帮助") || QUERY.matcher(text).matches()
                || text.matches("(?:看下|看看|查询|查一下|查看)?我?的?(?:基金)?持仓(?:情况|明细|有哪些|是多少)?[？?]?");
    }

    String reply(String text) throws SQLException {
        if (text.equals("持仓帮助")) return HELP;
        if (!Files.isRegularFile(file)) return "个人账本尚未导入，无法查账或记账。";
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + file.toUri() + "?mode=rw")) {
            if (text.startsWith("记成交")) return recordTrade(db, text);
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
}
