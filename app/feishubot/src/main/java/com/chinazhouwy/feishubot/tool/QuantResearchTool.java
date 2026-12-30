package com.chinazhouwy.feishubot.tool;

import com.chinazhouwy.feishubot.config.ModelConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * R-004 公开市场 ETF 确定性量化回测只读工具（无实盘交易、无真实账户、无任意代码执行）。
 *
 * <p>支持两种隔离执行路径：
 * <ol>
 *   <li>Unix Domain Socket（如 {@code /run/quant-idea.sock}，基于 Java 21 {@link UnixDomainSocketAddress}，对接 {@code quant-idea@.service}）</li>
 *   <li>本地确定性 Python 回测引擎（通过 {@link QuantResearch#interpret} 解析参数后，清除 ARENA_LLM_* 环境变量再拉起 {@code research.ideas}）</li>
 * </ol>
 * 任何配置不符、参数不支持、行情缺口或引擎失败均如实返回错误，绝不伪造成功。
 */
@Component
public final class QuantResearchTool {
    private static final Logger log = LoggerFactory.getLogger(QuantResearchTool.class);
    private static final int MAX_IDEA_CHARS = 400;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final BacktestExecutor executor;

    @Autowired
    public QuantResearchTool(
            @Value("${feishu.quant.socket-path:}") String socketPath,
            @Value("${feishu.quant.python-bin:}") String pythonBin,
            @Value("${feishu.quant.workdir:}") String workdir) {
        this(defaultExecutor(socketPath, pythonBin, workdir));
    }

    /** 离线单测可直接注入可控执行器，不触碰真实模型与本地 Python 引擎。 */
    public QuantResearchTool(BacktestExecutor executor) {
        this.executor = executor;
    }

    @Tool(name = "quant_backtest", readOnly = true,
            description = "对公开 ETF（红利低波512890、上证红利510880、沪深300ETF510300、黄金ETF518880）"
                    + "执行确定性历史回测（hold/trend/cross/grid），返回参数、回测区间、成本、风险与同本金持有对比。仅研究回测，不涉及真实账户或交易。")
    public ToolResultBlock backtest(
            @ToolParam(name = "idea", description = "公开市场 ETF 策略假设，不超过 400 字，例如：用红利低波512890做60日均线趋势策略，60%底仓，近3年，1万元")
                    String idea) {
        if (idea == null || idea.isBlank()) {
            return ToolResultBlock.error("请提供明确的 ETF 策略假设。");
        }
        String normalized = idea.strip();
        if (normalized.length() > MAX_IDEA_CHARS) {
            return ToolResultBlock.error("策略假设过长（最多 " + MAX_IDEA_CHARS + " 字），请精简后重试。");
        }
        String id = stableId(normalized);
        try {
            BacktestOutcome outcome = executor.execute(id, normalized);
            return switch (outcome) {
                case BacktestOutcome.Success s -> ToolResultBlock.success(formatSuccess(s));
                case BacktestOutcome.Unsupported u -> ToolResultBlock.error("当前策略假设暂不支持：" + u.reason());
                case BacktestOutcome.Failed f -> ToolResultBlock.error("回测执行失败（未伪造结果）：" + f.error());
            };
        } catch (Exception e) {
            log.warn("quant_backtest 执行异常 id={} err={}", id, e.getMessage());
            return ToolResultBlock.error("回测执行失败：" + e.getMessage());
        }
    }

    private static String formatSuccess(BacktestOutcome.Success s) {
        return """
                回测编号：%s
                标的与策略：%s（%s）
                回测区间：%s
                策略收益：%s｜最大回撤：%s｜交易成本：%s
                同本金买入持有：%s
                说明：%s""".formatted(
                s.id(), s.symbol(), s.strategySummary(), s.dateRange(),
                s.strategyReturn(), s.maxDrawdown(), s.tradingCost(),
                s.buyHoldReturn(), s.note());
    }

    /** 对相同规范化策略假设生成 24 位稳定十六进制 ID，便于幂等复用缓存结果。 */
    static String stableId(String idea) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(idea.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    static BacktestOutcome parseEngineResponse(String id, String rawJson) throws IOException {
        JsonNode root = JSON.readTree(rawJson);
        if (root == null || !root.isObject()) {
            return new BacktestOutcome.Failed("回测引擎返回了非 JSON 对象");
        }
        if (root.path("unsupported").asBoolean(false) || "unsupported".equalsIgnoreCase(root.path("status").asText())) {
            return new BacktestOutcome.Unsupported(root.path("reason").asText("仅支持 4 只公开 ETF 与 hold/trend/cross/grid 四种策略"));
        }
        if (root.has("error") && !root.path("error").asText("").isBlank()) {
            return new BacktestOutcome.Failed(root.path("error").asText());
        }
        // 1. 优先识别 my-quant research.ideas 标准输出结构：{title, start, end, capital, logic, strategy:{final,gain,drawdown,trades,costs}, hold:{...}}
        JsonNode data = root.has("result") && root.path("result").isObject() ? root.path("result") : root;
        if (data.has("strategy") && data.path("strategy").isObject() && data.has("hold") && data.path("hold").isObject()) {
            JsonNode st = data.path("strategy");
            JsonNode hd = data.path("hold");
            String title = data.path("title").asText(data.path("rule").path("symbol").asText("ETF"));
            String kind = data.path("rule").path("kind").asText("backtest");
            String range = data.path("start").asText("-") + " ~ " + data.path("end").asText("-")
                    + (data.has("capital") ? "（本金 " + data.path("capital").asText() + " 元）" : "");
            String strategyRet = formatPct(st.path("gain")) + "（期末 " + formatMoney(st.path("final")) + "，成交 " + st.path("trades").asText("-") + " 次）";
            String drawdown = formatPct(st.path("drawdown"));
            String cost = formatMoney(st.path("costs"));
            String buyHold = formatPct(hd.path("gain")) + "（期末 " + formatMoney(hd.path("final")) + "，最大回撤 " + formatPct(hd.path("drawdown")) + "）";
            String logic = data.path("logic").asText("");
            String note = (logic.isBlank() ? "" : logic + " ") + "结果已落盘，可在策略管理面板查看完整详情（仅历史模拟，不构成投资建议）。";
            return new BacktestOutcome.Success(
                    data.path("id").asText(id), title, kind, range,
                    strategyRet, drawdown, cost, buyHold, note.strip());
        }
        // 2. 兼容通用 reply / metrics 格式
        String text = root.path("reply").asText("");
        if (!text.isBlank()) {
            return new BacktestOutcome.Success(
                    root.path("id").asText(id),
                    root.path("symbol").asText("ETF"),
                    root.path("kind").asText("backtest"),
                    root.path("range").asText("-"),
                    root.path("strategy_return").asText("-"),
                    root.path("max_drawdown").asText("-"),
                    root.path("cost").asText("-"),
                    root.path("buy_hold_return").asText("-"),
                    text
            );
        }
        JsonNode metrics = root.has("metrics") ? root.path("metrics") : root;
        return new BacktestOutcome.Success(
                root.path("id").asText(id),
                root.path("rule").path("symbol").asText(root.path("symbol").asText("-")),
                root.path("rule").path("kind").asText(root.path("kind").asText("-")),
                metrics.path("start_date").asText("-") + " ~ " + metrics.path("end_date").asText("-"),
                metrics.path("total_return_pct").asText("-"),
                metrics.path("max_drawdown_pct").asText("-"),
                metrics.path("total_fee").asText("-"),
                metrics.path("benchmark_return_pct").asText("-"),
                root.path("summary").asText("结果已落盘，可在策略管理面板查看完整详情。")
        );
    }

    private static String formatPct(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return "-";
        if (node.isNumber()) {
            double v = node.asDouble();
            return String.format(Locale.ROOT, "%+.2f%%", v);
        }
        return node.asText("-");
    }

    private static String formatMoney(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return "-";
        if (node.isNumber()) {
            return String.format(Locale.ROOT, "%.2f 元", node.asDouble());
        }
        return node.asText("-");
    }

    private static BacktestExecutor defaultExecutor(String socketPath, String pythonBin, String workdir) {
        if (socketPath != null && !socketPath.isBlank()) {
            Path sock = Path.of(socketPath.trim());
            return (id, idea) -> invokeUnixSocket(sock, id, idea);
        }
        if (pythonBin != null && !pythonBin.isBlank()) {
            Path py = Path.of(pythonBin.trim());
            Path dir = (workdir == null || workdir.isBlank()) ? null : Path.of(workdir.trim());
            return (id, idea) -> invokeLocalPython(py, dir, id, idea);
        }
        return (id, idea) -> new BacktestOutcome.Failed(
                "未配置回测后端（请设置 feishu.quant.socket-path 或 feishu.quant.python-bin）");
    }

    private static BacktestOutcome invokeUnixSocket(Path socketPath, String id, String idea) throws IOException {
        if (!Files.exists(socketPath)) {
            return new BacktestOutcome.Failed("回测 Unix 套接字不存在: " + socketPath);
        }
        UnixDomainSocketAddress address = UnixDomainSocketAddress.of(socketPath);
        String reqJson = JSON.writeValueAsString(Map.of("id", id, "idea", idea)) + "\n";
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(address);
            ByteBuffer out = ByteBuffer.wrap(reqJson.getBytes(StandardCharsets.UTF_8));
            while (out.hasRemaining()) {
                channel.write(out);
            }
            channel.shutdownOutput();
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            ByteBuffer buf = ByteBuffer.allocate(4096);
            while (channel.read(buf) != -1) {
                buf.flip();
                response.write(buf.array(), 0, buf.limit());
                buf.clear();
            }
            String body = response.toString(StandardCharsets.UTF_8).strip();
            if (body.isEmpty()) {
                return new BacktestOutcome.Failed("回测服务返回了空响应");
            }
            return parseEngineResponse(id, body);
        }
    }

    private static BacktestOutcome invokeLocalPython(Path pythonBin, Path workdir, String id, String idea)
            throws IOException, InterruptedException {
        ModelConfig cfg = ModelConfig.quantResearch();
        JsonNode rule = QuantResearch.interpret(idea, cfg);
        if (rule.path("unsupported").asBoolean(false)) {
            return new BacktestOutcome.Unsupported("仅支持 4 只公开 ETF 与 hold/trend/cross/grid 四种策略，不支持择股/杠杆/实盘条件。");
        }
        ProcessBuilder pb = new ProcessBuilder(pythonBin.toString(), "-B", "-m", "research.ideas");
        if (workdir != null) pb.directory(workdir.toFile());
        pb.redirectErrorStream(true);
        pb.environment().keySet().removeIf(k -> k.startsWith("ARENA_LLM_") || k.startsWith("MINIHARNESS_"));
        Process proc = pb.start();
        try (var stdin = proc.getOutputStream()) {
            JSON.writeValue(stdin, Map.of("rule", rule, "model", cfg.model(), "id", id));
        }
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        boolean finished = proc.waitFor(45, TimeUnit.SECONDS);
        if (!finished) {
            proc.destroyForcibly();
            return new BacktestOutcome.Failed("本地回测引擎超时（>45s）");
        }
        if (proc.exitValue() != 0) {
            return new BacktestOutcome.Failed("本地回测引擎异常退出 exit=" + proc.exitValue());
        }
        return parseEngineResponse(id, output);
    }

    @FunctionalInterface
    public interface BacktestExecutor {
        BacktestOutcome execute(String id, String idea) throws Exception;
    }

    public sealed interface BacktestOutcome permits BacktestOutcome.Success, BacktestOutcome.Unsupported, BacktestOutcome.Failed {
        record Success(
                String id, String symbol, String strategySummary, String dateRange,
                String strategyReturn, String maxDrawdown, String tradingCost,
                String buyHoldReturn, String note) implements BacktestOutcome {}
        record Unsupported(String reason) implements BacktestOutcome {}
        record Failed(String error) implements BacktestOutcome {}
    }
}
