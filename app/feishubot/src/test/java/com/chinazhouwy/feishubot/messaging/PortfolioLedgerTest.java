package com.chinazhouwy.feishubot.messaging;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

class PortfolioLedgerTest {
    @Test void queryAndRecord(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("portfolio.db");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var s = db.createStatement()) {
            s.execute("CREATE TABLE daily_operations(day,pool,code,side,shares,amount_cents,ref,source,PRIMARY KEY(pool,day,ref))");
            s.execute("CREATE TABLE daily_positions(day,pool,code,name,shares,nav_day,value_cents,profit_cents,source,sub,share_class)");
            s.execute("INSERT INTO daily_positions VALUES('2025-01-01','支付宝','000001','测试',NULL,NULL,12000,NULL,'截图','x','A')");
            s.execute("CREATE VIEW latest_positions AS SELECT * FROM daily_positions");
            s.execute("CREATE TABLE daily_marks(pool,code,sub,share_class,snapshot_day,run_day,price_day,estimate_cents,reason)");
            s.execute("INSERT INTO daily_marks VALUES('支付宝','000001','x','A','2025-01-01','2025-01-05','2025-01-03',11600,'测试')");
        }
        var ledger = new PortfolioLedger(file);
        assertThat(ledger.reply("最新持仓")).contains("120.00", "未知");
        assertThat(ledger.reply("每日明细 2025-01-01")).contains("测试", "000001");
        assertThat(ledger.reply("持仓明细 天天基金")).contains("没有匹配");
        assertThat(ledger.reply("每日操作 2025-01-01")).contains("实际操作未知");
        assertThat(ledger.reply("最新估值")).contains("116.00", "2025-01-03");
        var summary = ledger.report("分析我的持仓");
        assertThat(summary.facts()).contains("支付宝", "-4.00");
        assertThat(summary.bands()).contains("低于快照").doesNotContain("支付宝", "000001", "测试", "4.00");
        String trade = "记成交 2025-01-01 支付宝 000001 申购 1.23 4.05 a1";
        assertThat(ledger.reply(trade)).contains("已登记");
        assertThat(ledger.reply(trade)).contains("未重复");
        assertThat(ledger.report("分析持仓 支付宝").facts()).contains("成交待对账").doesNotContain("-4.00");
        assertThat(ledger.reply(trade.replace("2025","2099"))).contains("未来");
        assertThat(ledger.reply("每日操作 2025-01-01")).containsOnlyOnce("4.05");
        assertThat(ledger.reply("持仓明细 000001")).contains("120.00");
    }
}
